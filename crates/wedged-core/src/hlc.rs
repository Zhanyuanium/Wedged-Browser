//! Hybrid logical clock. Only the runtime samples the wall clock.
use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, PartialEq, Eq, PartialOrd, Ord, Serialize, Deserialize)]
pub struct Hlc {
    pub physical_unix_ms: i64,
    pub logical_counter: u32,
    pub device_node_id: String,
}

impl Hlc {
    pub fn new(device_node_id: impl Into<String>) -> Self {
        Self {
            physical_unix_ms: 0,
            logical_counter: 0,
            device_node_id: device_node_id.into(),
        }
    }

    pub fn tick(&mut self, now_unix_ms: i64) -> Self {
        self.receive(now_unix_ms, &self.clone())
    }

    pub fn receive(&mut self, now_unix_ms: i64, remote: &Self) -> Self {
        let latest = self.physical_unix_ms.max(remote.physical_unix_ms);
        let counter = match self.physical_unix_ms.cmp(&remote.physical_unix_ms) {
            std::cmp::Ordering::Equal => self.logical_counter.max(remote.logical_counter),
            std::cmp::Ordering::Greater => self.logical_counter,
            std::cmp::Ordering::Less => remote.logical_counter,
        };
        let (next, carry) = counter.overflowing_add(1);
        self.physical_unix_ms = if now_unix_ms > latest {
            now_unix_ms
        } else {
            latest.checked_add(i64::from(carry)).expect("HLC exhausted")
        };
        self.logical_counter = if now_unix_ms > latest { 0 } else { next };
        self.clone()
    }

    /// Bias the sign bit so SQLite BINARY ordering matches derived tuple Ord.
    pub fn encode(&self) -> String {
        format!(
            "{:016x}:{:08x}:{}",
            self.physical_unix_ms ^ i64::MIN,
            self.logical_counter,
            self.device_node_id
        )
    }

    pub fn decode(wire: &str) -> Option<Self> {
        let mut parts = wire.splitn(3, ':');
        let (p, l, id) = (parts.next()?, parts.next()?, parts.next()?);
        if p.len() != 16 || l.len() != 8 || id.is_empty() {
            return None;
        }
        Some(Self {
            physical_unix_ms: (u64::from_str_radix(p, 16).ok()? as i64) ^ i64::MIN,
            logical_counter: u32::from_str_radix(l, 16).ok()?,
            device_node_id: id.into(),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn equal_physical_time_increments_larger_counter() {
        let mut local = Hlc::new("local");
        let mut remote = Hlc::new("remote");
        for _ in 0..4 {
            remote.tick(100);
        }
        local.tick(100);
        assert_eq!(local.receive(99, &remote).logical_counter, 4);
        assert_eq!(local.receive(99, &remote).logical_counter, 5);
        assert_eq!(local.receive(101, &remote).logical_counter, 0);
        assert_eq!(local.device_node_id, "local");
    }

    #[test]
    fn skew_merge_carry_and_wire_order() {
        let mut a = Hlc::new("a");
        let mut b = Hlc::new("b:2");
        let first = a.tick(30);
        let rolled = a.tick(10);
        let tied = b.tick(30);
        let future = b.tick(500);
        let merged = a.receive(20, &future);
        let mut overflow = merged.clone();
        overflow.logical_counter = u32::MAX;
        let carried = a.receive(0, &overflow);
        assert_eq!(
            (carried.physical_unix_ms, carried.logical_counter),
            (501, 0)
        );
        let negative = Hlc {
            physical_unix_ms: -1,
            ..first.clone()
        };
        let seq = [
            negative, first, tied, rolled, future, merged, overflow, carried,
        ];
        for t in &seq {
            assert_eq!(Hlc::decode(&t.encode()).as_ref(), Some(t));
        }
        for pair in seq.windows(2) {
            assert!(pair[0] < pair[1]);
            assert!(pair[0].encode() < pair[1].encode());
        }
    }
}
