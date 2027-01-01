use crate::{Model, OmniBarSuggestion, OmniBarSuggestionKind as Kind, Result, schema::SEARCH};
use rusqlite::Connection;
use url::Url;

fn navigation(input: &str) -> Option<String> {
    let input = input.trim();
    if input.is_empty() || input.chars().any(|c| c.is_whitespace() || c.is_control()) {
        return None;
    }
    if input.eq_ignore_ascii_case("about:blank") {
        return Some("about:blank".into());
    }
    if let Some(url) = crate::sync::parse_file_url(input) {
        return Some(url.into());
    }
    let explicit = input.contains("://");
    let url = if explicit {
        Url::parse(input)
    } else {
        Url::parse(&format!("https://{input}"))
    }
    .ok()?;
    if crate::sync::is_project_url(&url) {
        return Some(url.into());
    }
    if !crate::sync::is_web_url(&url) {
        return None;
    }
    let host = url.host_str()?;
    (explicit || host.contains('.') || host == "localhost" || host.starts_with('['))
        .then(|| url.to_string())
}

fn search(model: &Model, input: &str) -> String {
    let encoded: String = url::form_urlencoded::byte_serialize(input.as_bytes()).collect();
    model.settings[SEARCH].replace("{query}", &encoded.replace('+', "%20"))
}

pub fn normalize_url(model: &Model, input: &str) -> String {
    navigation(input).unwrap_or_else(|| search(model, input.trim()))
}

pub(crate) fn query(
    conn: &Connection,
    model: &Model,
    input: &str,
    limit: usize,
    locale: crate::i18n::Locale,
) -> Result<Vec<OmniBarSuggestion>> {
    let q = input.trim();
    if q.is_empty() || limit == 0 {
        return Ok(vec![]);
    }
    let mut results = Vec::new();
    let mut push = |id: String, kind, title: String, url: String, score, tab_id| {
        results.push(OmniBarSuggestion {
            id,
            kind,
            title,
            subtitle: url.clone(),
            url_or_action: url,
            score,
            tab_id,
        });
    };
    if let Some(url) = navigation(q) {
        push("nav".into(), Kind::NavigateUrl, url.clone(), url, 100, None);
    }
    push(
        "search".into(),
        Kind::WebSearch,
        locale.text("address.searchFor").replace("{query}", q),
        search(model, q),
        50,
        None,
    );
    let lower = q.to_lowercase();
    for p in model.projects.values() {
        if p.display_name.to_lowercase().contains(&lower)
            || p.entry_url.to_lowercase().contains(&lower)
        {
            push(
                format!("project:{}", p.id),
                Kind::LocalProject,
                p.display_name.clone(),
                p.entry_url.clone(),
                85,
                None,
            );
        }
    }
    // Quote each term, including FTS operators, and never parse user syntax.
    let terms = q
        .split(|c: char| !c.is_alphanumeric())
        .filter(|s| !s.is_empty())
        .take(32)
        .map(|s| format!("\"{s}\"*"))
        .collect::<Vec<_>>()
        .join(" AND ");
    if !terms.is_empty() {
        for (table, kind, base) in [
            ("tabs_fts", Kind::OpenTab, 90),
            ("bookmarks_fts", Kind::Bookmark, 80),
            ("history_fts", Kind::History, 70),
        ] {
            // A replicated tab may arrive before its space. Filter such
            // postings before LIMIT so they cannot crowd out visible tabs.
            let visible = if kind == Kind::OpenTab {
                "AND EXISTS (SELECT 1 FROM tabs t JOIN spaces s
                    ON s.id=json_extract(t.payload,'$.tab.spaceId')
                    WHERE t.id=tabs_fts.id AND s.deleted_at_hlc IS NULL)"
            } else {
                ""
            };
            let sql = format!(
                "SELECT id,title,url,
                CASE WHEN lower(title)=lower(?3) THEN 4
                     WHEN instr(lower(title),lower(?3))=1 THEN 2 ELSE 0 END AS boost
                FROM {table} WHERE {table} MATCH ?1 {visible}
                ORDER BY boost DESC,rank,id DESC LIMIT ?2"
            );
            let mut stmt = conn.prepare_cached(&sql)?;
            let rows = stmt.query_map(
                (&terms, i64::try_from(limit).unwrap_or(i64::MAX), q),
                |row| {
                    Ok((
                        row.get::<_, String>(0)?,
                        row.get::<_, String>(1)?,
                        row.get::<_, String>(2)?,
                        row.get::<_, i32>(3)?,
                    ))
                },
            )?;
            for row in rows {
                let (id, title, url, boost) = row?;
                push(
                    format!("{table}:{id}"),
                    kind,
                    title,
                    url,
                    base + boost,
                    (kind == Kind::OpenTab).then_some(id),
                );
            }
        }
    }
    results.sort_by_key(|r| std::cmp::Reverse(r.score));
    results.truncate(limit);
    Ok(results)
}
