//! Canonical fractional keys never end in zero. This leaves room before
//! every key, even when the lower bound is a prefix of the upper bound.
use std::collections::BTreeSet;

const DIGITS: &[u8] = b"0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";

pub fn valid_key(key: &str) -> bool {
    !key.is_empty() && !key.ends_with('0') && key.bytes().all(|c| c.is_ascii_alphanumeric())
}

pub fn key_between(prev: Option<&str>, next: Option<&str>) -> Option<String> {
    if prev.into_iter().chain(next).any(|k| !valid_key(k))
        || matches!((prev,next), (Some(a), Some(b)) if a>=b)
    {
        return None;
    }
    let mut lo = prev.unwrap_or("").bytes();
    let mut hi = next.unwrap_or("").bytes();
    let mut key = String::new();
    loop {
        let a = lo.next().map_or(0, |c| DIGITS.binary_search(&c).unwrap());
        let b = hi
            .next()
            .map_or(DIGITS.len(), |c| DIGITS.binary_search(&c).unwrap());
        if b > a + 1 {
            key.push(DIGITS[(a + b) / 2] as char);
            return Some(key);
        }
        key.push(DIGITS[a] as char);
        if a < b {
            hi = "".bytes();
        }
    }
}

/// Follow proposed ancestors, also rejecting a pre-existing corrupt loop.
pub fn would_create_cycle<'a>(
    tab_id: &str,
    mut parent: Option<&'a str>,
    parent_of: impl Fn(&str) -> Option<&'a str>,
) -> bool {
    let mut seen = BTreeSet::new();
    while let Some(id) = parent {
        if id == tab_id || !seen.insert(id) {
            return true;
        }
        parent = parent_of(id);
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn dense_insertions() {
        let mut keys = vec![
            "1".to_string(),
            "101".to_string(),
            "11".to_string(),
            "z".to_string(),
        ];
        for n in 0..2000 {
            let i = match n % 4 {
                0 => 0,
                1 => keys.len(),
                2 => 1,
                _ => (n * 17) % keys.len(),
            };
            let key = key_between(
                i.checked_sub(1).map(|p| keys[p].as_str()),
                keys.get(i).map(String::as_str),
            )
            .unwrap();
            assert!(valid_key(&key));
            keys.insert(i, key);
        }
        assert!(keys.windows(2).all(|w| w[0] < w[1]));
        assert!(key_between(Some("a"), Some("a")).is_none());
        assert!(key_between(None, Some("0")).is_none());
    }
}
