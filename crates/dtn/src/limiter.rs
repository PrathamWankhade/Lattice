//! Per-link token bucket.
//!
//! A relay cannot rate-limit by sender identity when the sender is sealed, so
//! the only enforceable scope is the BLE link itself. One limiter per peer
//! connection, refilled continuously.

pub struct LinkLimiter {
    capacity: u32,
    tokens: u32,
    refill_per_sec: f64,
    last: u64,
}

impl LinkLimiter {
    pub fn per_minute(per_minute: u32) -> Self {
        let capacity = per_minute.max(1);
        Self {
            capacity,
            tokens: capacity,
            refill_per_sec: capacity as f64 / 60.0,
            last: 0,
        }
    }

    /// Last time this limiter was consulted, for pruning idle peers.
    pub fn last_used(&self) -> u64 {
        self.last
    }

    pub fn try_take(&mut self, now: u64) -> bool {
        let elapsed = now.saturating_sub(self.last);
        if elapsed > 0 {
            let refill = (elapsed as f64 * self.refill_per_sec) as u32;
            self.tokens = self.tokens.saturating_add(refill).min(self.capacity);
            self.last = now;
        }
        if self.tokens > 0 {
            self.tokens -= 1;
            true
        } else {
            false
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn drains_then_refills() {
        let mut limiter = LinkLimiter::per_minute(10);
        for _ in 0..10 {
            assert!(limiter.try_take(100));
        }
        assert!(!limiter.try_take(100));
        // 6 seconds at 10/min = 1 token.
        assert!(limiter.try_take(106));
    }
}
