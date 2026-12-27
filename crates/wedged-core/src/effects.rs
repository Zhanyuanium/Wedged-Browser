use crate::sync::{Entity, EntityType};

/// Identifiers for append-only visits and new settings are allocated by
/// storage, never by the deterministic reducer.
#[derive(Debug, Clone, PartialEq)]
pub enum Effect {
    Put {
        id: Option<String>,
        record: Box<Entity>,
    },
    Delete {
        kind: EntityType,
        id: String,
    },
    Rejected(&'static str),
}

impl Effect {
    pub(crate) fn allocate(record: Entity) -> Self {
        Self::Put {
            id: None,
            record: Box::new(record),
        }
    }
    pub(crate) fn put(id: &str, record: Entity) -> Self {
        Self::Put {
            id: Some(id.into()),
            record: Box::new(record),
        }
    }
}
