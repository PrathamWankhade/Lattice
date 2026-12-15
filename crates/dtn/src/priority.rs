//! Priority aging so a low-priority bundle is not starved forever.

use mesh_protocol::bundle::BundlePriority;
use mesh_protocol::packet::Flags;

/// One priority point per 10 minutes of age.
pub const AGING_SECS: u64 = 600;
pub const MAX_PRIORITY: u8 = 255;

pub fn effective_priority(base: u8, created_at: u64, now: u64) -> u8 {
    let age_points = now.saturating_sub(created_at) / AGING_SECS;
    (base as u64 + age_points).min(MAX_PRIORITY as u64) as u8
}

pub fn priority_for_flags(flags: Flags) -> u8 {
    BundlePriority::from_flags(flags).code()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ages_up_and_caps() {
        assert_eq!(effective_priority(50, 1_000, 1_000), 50);
        assert_eq!(effective_priority(50, 1_000, 1_600), 51);
        assert_eq!(effective_priority(250, 0, u64::MAX / 2), MAX_PRIORITY);
    }

    #[test]
    fn sos_outranks_ack() {
        let sos = Flags::default().with(Flags::HIGH_PRIORITY_SOS);
        let ack = Flags::default().with(Flags::REQUIRES_ACK);
        assert!(priority_for_flags(sos) > priority_for_flags(ack));
        assert!(priority_for_flags(ack) > priority_for_flags(Flags::default()));
    }
}
