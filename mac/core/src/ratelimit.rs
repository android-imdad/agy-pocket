//! Failed-authentication rate limiting per client IP.

use std::collections::{HashMap, VecDeque};
use std::net::IpAddr;

pub const MAX_FAILURES: usize = 10;
pub const WINDOW_MS: u64 = 15 * 60 * 1000;
pub const BLOCK_MS: u64 = 15 * 60 * 1000;

#[derive(Default)]
struct Entry {
    failures: VecDeque<u64>,
    blocked_until: Option<u64>,
}

/// After `max_failures` failures within `window_ms`, an address is blocked for
/// `block_ms`.
pub struct RateLimiter {
    max_failures: usize,
    window_ms: u64,
    block_ms: u64,
    entries: HashMap<IpAddr, Entry>,
}

impl Default for RateLimiter {
    fn default() -> Self {
        RateLimiter::new(MAX_FAILURES, WINDOW_MS, BLOCK_MS)
    }
}

impl RateLimiter {
    pub fn new(max_failures: usize, window_ms: u64, block_ms: u64) -> Self {
        RateLimiter {
            max_failures,
            window_ms,
            block_ms,
            entries: HashMap::new(),
        }
    }

    pub fn is_blocked(&mut self, ip: IpAddr, now: u64) -> bool {
        match self.entries.get_mut(&ip) {
            Some(e) => match e.blocked_until {
                Some(t) if now < t => true,
                Some(_) => {
                    e.blocked_until = None;
                    e.failures.clear();
                    false
                }
                None => false,
            },
            None => false,
        }
    }

    pub fn record_failure(&mut self, ip: IpAddr, now: u64) {
        let e = self.entries.entry(ip).or_default();
        while e
            .failures
            .front()
            .is_some_and(|&t| now.saturating_sub(t) >= self.window_ms)
        {
            e.failures.pop_front();
        }
        e.failures.push_back(now);
        if e.failures.len() >= self.max_failures {
            e.blocked_until = Some(now + self.block_ms);
        }
    }

    pub fn record_success(&mut self, ip: IpAddr) {
        self.entries.remove(&ip);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn blocks_after_ten_failures_for_fifteen_minutes() {
        let ip: IpAddr = "192.168.1.9".parse().unwrap();
        let other: IpAddr = "192.168.1.10".parse().unwrap();
        let mut r = RateLimiter::default();
        for i in 0..9 {
            r.record_failure(ip, i);
            assert!(!r.is_blocked(ip, i));
        }
        r.record_failure(ip, 9);
        assert!(r.is_blocked(ip, 10));
        assert!(!r.is_blocked(other, 10));
        assert!(r.is_blocked(ip, 9 + BLOCK_MS - 1));
        assert!(!r.is_blocked(ip, 9 + BLOCK_MS));
    }

    #[test]
    fn old_failures_age_out() {
        let ip: IpAddr = "10.0.0.1".parse().unwrap();
        let mut r = RateLimiter::new(3, 100, 1000);
        r.record_failure(ip, 0);
        r.record_failure(ip, 10);
        r.record_failure(ip, 200);
        assert!(!r.is_blocked(ip, 201));
        r.record_failure(ip, 210);
        r.record_failure(ip, 220);
        assert!(r.is_blocked(ip, 221));
        r.record_success(ip);
        assert!(!r.is_blocked(ip, 222));
    }
}
