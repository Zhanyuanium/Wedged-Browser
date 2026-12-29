//! Transaction boundary for projections, full-text indexes, clock and outbox.
use crate::{
    hlc::Hlc,
    sync::{Entity, EntityType, OpKind, SyncOp},
    *,
};
use rusqlite::{Connection, OptionalExtension, params};
use std::path::Path;

pub(crate) struct Store {
    pub conn: Connection,
    pub clock: Hlc,
}

impl Store {
    pub fn open(path: &Path) -> Result<(Self, Model)> {
        let mut conn = Connection::open(path)?;
        conn.execute_batch(
            "
            PRAGMA journal_mode=WAL;
            PRAGMA synchronous=NORMAL;
            PRAGMA foreign_keys=ON;
        ",
        )?;
        let tx = conn.transaction()?;
        tx.execute_batch("
            CREATE TABLE IF NOT EXISTS device(clock TEXT NOT NULL);
            CREATE TABLE IF NOT EXISTS custom_filter_lists(
                name TEXT PRIMARY KEY NOT NULL, raw_rules TEXT NOT NULL
            );
            CREATE TABLE IF NOT EXISTS sync_oplog(
                op_id TEXT PRIMARY KEY NOT NULL,
                hlc TEXT NOT NULL, entity_type TEXT NOT NULL, entity_id TEXT NOT NULL,
                op_kind TEXT NOT NULL, payload TEXT, synced_watermark INTEGER
            );
            CREATE INDEX IF NOT EXISTS outbox ON sync_oplog(hlc,op_id) WHERE synced_watermark IS NULL;
            CREATE VIRTUAL TABLE IF NOT EXISTS tabs_fts USING fts5(id UNINDEXED,title,url);
            CREATE VIRTUAL TABLE IF NOT EXISTS bookmarks_fts USING fts5(id UNINDEXED,title,url);
            CREATE VIRTUAL TABLE IF NOT EXISTS history_fts USING fts5(id UNINDEXED,title,url);
        ")?;
        for kind in EntityType::ALL {
            let table = kind.table();
            tx.execute_batch(&format!("CREATE TABLE IF NOT EXISTS {table}(
                id TEXT PRIMARY KEY NOT NULL, hlc TEXT NOT NULL, op_id TEXT NOT NULL REFERENCES sync_oplog(op_id),
                payload TEXT, deleted_at_hlc TEXT
            )"))?;
        }
        // Tabs are tombstoned before compaction, so a foreign key alone
        // would leave native checkpoints behind until physical deletion.
        tx.execute_batch("
            CREATE TABLE IF NOT EXISTS tab_native_state(
                tab_id TEXT NOT NULL REFERENCES tabs(id) ON DELETE CASCADE,
                kind TEXT NOT NULL, payload BLOB NOT NULL,
                PRIMARY KEY(tab_id, kind)
            ) WITHOUT ROWID;
            CREATE TRIGGER IF NOT EXISTS clear_tab_native_state
            AFTER UPDATE OF deleted_at_hlc ON tabs WHEN NEW.deleted_at_hlc IS NOT NULL
            BEGIN
                DELETE FROM tab_native_state WHERE tab_id=NEW.id;
            END;
            CREATE INDEX IF NOT EXISTS settings_by_key ON settings(json_extract(payload,'$.setting.key'),hlc,op_id);
        ")?;
        let clock = match tx
            .query_row("SELECT clock FROM device", [], |r| r.get::<_, String>(0))
            .optional()?
        {
            Some(wire) => decode(&wire)?,
            None => {
                let clock = Hlc::new(new_id());
                tx.execute("INSERT INTO device(clock) VALUES (?)", [clock.encode()])?;
                clock
            }
        };
        let model = load(&tx, &clock.device_node_id)?;
        tx.commit()?;
        Ok((Self { conn, clock }, model))
    }

    pub fn commit(&mut self, effects: Vec<Effect>, now: i64) -> Result<()> {
        let mut clock = self.clock.clone();
        let tx = self.conn.transaction()?;
        for effect in effects {
            let (entity_type, entity_id, payload) = match effect {
                Effect::Rejected(msg) => return Err(CoreError::Invalid(msg)),
                Effect::Delete { kind, id } => (kind, id, None),
                Effect::Put { id, record } => {
                    let id = match (id, record.as_ref()) {
                        (Some(id), _) => id,
                        (None, Entity::Setting { key, .. }) => {
                            let sql = "SELECT id FROM settings
                                WHERE json_extract(payload,'$.setting.key')=?
                                AND deleted_at_hlc IS NULL
                                ORDER BY hlc DESC,op_id DESC LIMIT 1";
                            tx.query_row(sql, [key], |r| r.get(0))
                                .optional()?
                                .unwrap_or_else(new_id)
                        }
                        (None, _) => new_id(),
                    };
                    (record.kind(), id, Some(*record))
                }
            };
            let op = SyncOp {
                op_id: new_id(),
                hlc: clock.tick(now),
                entity_type,
                entity_id,
                op_kind: if payload.is_some() {
                    OpKind::Put
                } else {
                    OpKind::Delete
                },
                payload,
                synced_watermark: None,
            };
            if !append(&tx, &op)? || !materialize(&tx, &op)? {
                return Err(CoreError::Invalid(
                    "stale operation or reused tombstoned ID",
                ));
            }
        }
        tx.execute("UPDATE device SET clock=?", [clock.encode()])?;
        tx.commit()?;
        self.clock = clock;
        Ok(())
    }

    pub fn apply_remote_op(&mut self, mut op: SyncOp, now: i64) -> Result<Option<Model>> {
        let mut clock = self.clock.clone();
        let tx = self.conn.transaction()?;
        // Received records are already known to the relay. Never echo them.
        op.synced_watermark.get_or_insert(0);
        if !append(&tx, &op)? {
            return Ok(None);
        }
        clock.receive(now, &op.hlc);
        let model = if materialize(&tx, &op)? {
            Some(load(&tx, &clock.device_node_id)?)
        } else {
            None
        };
        tx.execute("UPDATE device SET clock=?", [clock.encode()])?;
        tx.commit()?;
        self.clock = clock;
        Ok(model)
    }

    pub fn pending(&self, limit: usize) -> Result<Vec<SyncOp>> {
        let mut stmt = self.conn.prepare_cached(
            "SELECT op_id,hlc,entity_type,entity_id,op_kind,payload
            FROM sync_oplog WHERE synced_watermark IS NULL ORDER BY hlc,op_id LIMIT ?",
        )?;
        let mut rows = stmt.query([i64::try_from(limit).unwrap_or(i64::MAX)])?;
        let mut ops = Vec::new();
        while let Some(row) = rows.next()? {
            let table: String = row.get(2)?;
            let entity_type = EntityType::ALL
                .into_iter()
                .find(|kind| kind.table() == table)
                .ok_or(CoreError::Invalid("invalid entity type"))?;
            ops.push(SyncOp {
                op_id: row.get(0)?,
                hlc: decode(&row.get::<_, String>(1)?)?,
                entity_type,
                entity_id: row.get(3)?,
                op_kind: match row.get::<_, String>(4)?.as_str() {
                    "put" => OpKind::Put,
                    "delete" => OpKind::Delete,
                    _ => return Err(CoreError::Invalid("invalid operation")),
                },
                payload: row
                    .get::<_, Option<String>>(5)?
                    .map(|s| serde_json::from_str(&s))
                    .transpose()?,
                synced_watermark: None,
            });
        }
        Ok(ops)
    }

    pub fn snapshot(&self, id: &str) -> Result<Option<NavigationHistorySnapshot>> {
        let payload: Option<String> = self
            .conn
            .query_row(
                "SELECT payload FROM navigation_snapshots
            WHERE id=? AND deleted_at_hlc IS NULL",
                [id],
                |row| row.get(0),
            )
            .optional()?;
        match payload.map(|s| serde_json::from_str(&s)).transpose()? {
            Some(Entity::Navigation(s)) => Ok(Some(s)),
            None => Ok(None),
            _ => Err(CoreError::Invalid("invalid snapshot")),
        }
    }
}

fn decode(wire: &str) -> Result<Hlc> {
    Hlc::decode(wire).ok_or(CoreError::Invalid("invalid clock"))
}

fn append(conn: &Connection, op: &SyncOp) -> Result<bool> {
    if !op.valid() {
        return Err(CoreError::Invalid("invalid sync record"));
    }
    let kind = match op.op_kind {
        OpKind::Put => "put",
        OpKind::Delete => "delete",
    };
    let payload = op.payload.as_ref().map(serde_json::to_string).transpose()?;
    Ok(conn.execute(
        "INSERT INTO sync_oplog(op_id,hlc,entity_type,entity_id,op_kind,payload,synced_watermark)
        VALUES (?,?,?,?,?,?,?) ON CONFLICT(op_id) DO NOTHING",
        params![
            op.op_id,
            op.hlc.encode(),
            op.entity_type.table(),
            op.entity_id,
            kind,
            payload,
            op.synced_watermark
        ],
    )? == 1)
}

/// Permanent remove-wins tombstones, including delete-before-create. Among
/// live versions (or among deletes) break equal HLC ties with the operation ID.
fn materialize(conn: &Connection, op: &SyncOp) -> Result<bool> {
    let table = op.entity_type.table();
    let sql=format!("
        INSERT INTO {table}(id,hlc,op_id,payload,deleted_at_hlc)
        SELECT entity_id,hlc,op_id,payload,CASE WHEN op_kind='delete' THEN hlc END FROM sync_oplog WHERE op_id=?
        ON CONFLICT(id) DO UPDATE SET hlc=excluded.hlc,op_id=excluded.op_id,
            payload=excluded.payload,deleted_at_hlc=excluded.deleted_at_hlc
        WHERE ({table}.deleted_at_hlc IS NULL AND excluded.deleted_at_hlc IS NOT NULL)
           OR (({table}.deleted_at_hlc IS NULL)=(excluded.deleted_at_hlc IS NULL)
               AND (excluded.hlc,excluded.op_id)>({table}.hlc,{table}.op_id))
        RETURNING rowid
    ");
    let rowid: Option<i64> = conn
        .query_row(&sql, [&op.op_id], |row| row.get(0))
        .optional()?;
    let Some(rowid) = rowid else { return Ok(false) };
    if matches!(
        op.entity_type,
        EntityType::Tab | EntityType::Bookmark | EntityType::History
    ) {
        // Only disposable FTS postings use SQLite's implicit internal rowid.
        let fields = match &op.payload {
            Some(Entity::Tab(t)) => Some((&t.title, &t.url)),
            Some(Entity::Bookmark(e) | Entity::History(e)) => Some((&e.title, &e.url)),
            _ => None,
        };
        if let Some((title, url)) = fields {
            conn.execute(
                &format!("INSERT OR REPLACE INTO {table}_fts(rowid,id,title,url) VALUES (?,?,?,?)"),
                params![rowid, op.entity_id, title, url],
            )?;
        } else {
            conn.execute(&format!("DELETE FROM {table}_fts WHERE rowid=?"), [rowid])?;
        }
    }
    Ok(true)
}

fn load(conn: &Connection, device: &str) -> Result<Model> {
    let mut model = Model::new(device);
    for kind in [
        EntityType::Space,
        EntityType::Tab,
        EntityType::Session,
        EntityType::Setting,
        EntityType::Extension,
        EntityType::Pwa,
        EntityType::LocalProject,
    ] {
        // If two replicas independently initialize a setting, the latest key wins.
        let mut stmt = conn.prepare_cached(&format!(
            "SELECT id,payload FROM {} WHERE deleted_at_hlc IS NULL ORDER BY hlc,op_id",
            kind.table()
        ))?;
        let mut rows = stmt.query([])?;
        while let Some(row) = rows.next()? {
            let id: String = row.get(0)?;
            match serde_json::from_str(&row.get::<_, String>(1)?)? {
                Entity::Space(s) => {
                    model.spaces.insert(id, s);
                }
                Entity::Tab(t) => {
                    model.tabs.insert(id, t);
                }
                Entity::Setting { key, value } if schema::valid_setting(&key, &value) => {
                    model.settings.insert(key, value);
                }
                Entity::Extension(e) => {
                    model.extensions.insert(id, e);
                }
                Entity::Pwa(p) => {
                    model.pwas.insert(id, p);
                }
                Entity::LocalProject(p) => {
                    model.projects.insert(id, p);
                }
                Entity::Session { space_id, tab_id } if id == device => {
                    model.active_space_id = space_id;
                    model.active_tab_id = tab_id;
                }
                _ => {}
            }
        }
    }
    model.resolve_tree();
    if !model.spaces.contains_key(&model.active_space_id) {
        model.active_space_id = model
            .ordered_spaces()
            .first()
            .map(|s| s.id.clone())
            .unwrap_or_default();
    }
    if model
        .active_tab_id
        .as_ref()
        .is_some_and(|id| !model.tabs.contains_key(id))
    {
        model.active_tab_id = reducer::candidate(&model);
    }
    if let Some(id) = &model.active_tab_id {
        let tab = model.tabs.get_mut(id).unwrap();
        model.active_space_id = tab.space_id.clone();
        tab.memory_tier = TabMemoryTier::Active;
    }
    model.pending = conn.query_row(
        "SELECT count(*) FROM sync_oplog WHERE synced_watermark IS NULL",
        [],
        |r| r.get(0),
    )?;
    Ok(model)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn connection_schema_and_tombstones() -> Result<()> {
        let (mut store, _) = Store::open(Path::new(":memory:"))?;
        let conn = &store.conn;
        for pragma in ["synchronous", "foreign_keys"] {
            assert_eq!(
                conn.pragma_query_value(None, pragma, |row| row.get::<_, i64>(0))?,
                1
            );
        }
        for kind in EntityType::ALL {
            let pk = conn.query_row(
                "SELECT name,type FROM pragma_table_info(?) WHERE pk=1",
                [kind.table()],
                |row| Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?)),
            )?;
            assert_eq!(pk, ("id".into(), "TEXT".into()));
        }
        let id = new_id();
        let record = Entity::Bookmark(NavigationHistoryEntry {
            title: "Original".into(),
            url: "https://example.org/".into(),
        });
        store.commit(vec![Effect::put(&id, record.clone())], 100)?;
        store.commit(
            vec![Effect::Delete {
                kind: EntityType::Bookmark,
                id: id.clone(),
            }],
            101,
        )?;
        assert!(store.commit(vec![Effect::put(&id, record)], 102).is_err());
        let deleted: String = store.conn.query_row(
            "SELECT deleted_at_hlc FROM bookmarks WHERE id=?",
            [id],
            |row| row.get(0),
        )?;
        let ops = store.pending(10)?;
        assert_eq!(ops.len(), 2);
        assert_eq!(deleted, ops[1].hlc.encode());
        Ok(())
    }
}
