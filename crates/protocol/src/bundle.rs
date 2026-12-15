//! Bundle-level vocabulary shared by the router, the store and the UI.
//!
//! The wire format stays deliberately small: the outer frame carries only the
//! fields a relay must mutate (`ttl`, `hop_count`). Everything else — priority,
//! lifecycle status, custody — is local bundle metadata that never needs to be
//! trusted by a relay. Keeping the enum values stable matters because they are
//! persisted in SQLite and exposed through the FFI.

use crate::packet::Flags;

/// Delivery priority. The numeric values are the canonical persisted codes and
/// intentionally match the historic 50/100/200 scale so existing databases and
/// the priority-aging math keep working.
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord, Hash)]
#[repr(u8)]
pub enum BundlePriority {
    Bulk = 50,
    Normal = 100,
    Expedited = 200,
}

impl BundlePriority {
    pub const fn code(self) -> u8 {
        self as u8
    }

    /// Classify a stored priority byte. Unknown values are clamped into the
    /// nearest band rather than rejected, which keeps old rows readable.
    pub fn from_code(code: u8) -> Self {
        match code {
            0..=74 => Self::Bulk,
            75..=149 => Self::Normal,
            _ => Self::Expedited,
        }
    }

    /// SOS outranks acknowledged traffic, which outranks bulk relay traffic.
    pub fn from_flags(flags: Flags) -> Self {
        if flags.contains(Flags::HIGH_PRIORITY_SOS) {
            Self::Expedited
        } else if flags.contains(Flags::REQUIRES_ACK) {
            Self::Normal
        } else {
            Self::Bulk
        }
    }

    pub const fn label(self) -> &'static str {
        match self {
            Self::Bulk => "BULK",
            Self::Normal => "NORMAL",
            Self::Expedited => "EXPEDITED",
        }
    }
}

/// Lifecycle of a bundle inside the local store.
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord, Hash)]
#[repr(u8)]
pub enum BundleStatus {
    /// Waiting for any suitable peer.
    Pending = 0,
    /// Currently being offered to a peer.
    InTransit = 1,
    /// The destination acknowledged delivery.
    Delivered = 2,
    /// Lifetime elapsed before delivery.
    Expired = 3,
}

impl BundleStatus {
    pub const fn code(self) -> u8 {
        self as u8
    }

    pub fn from_code(code: u8) -> Self {
        match code {
            1 => Self::InTransit,
            2 => Self::Delivered,
            3 => Self::Expired,
            _ => Self::Pending,
        }
    }

    pub const fn label(self) -> &'static str {
        match self {
            Self::Pending => "QUEUED",
            Self::InTransit => "IN TRANSIT",
            Self::Delivered => "DELIVERED",
            Self::Expired => "EXPIRED",
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn priority_codes_are_stable() {
        assert_eq!(BundlePriority::Bulk.code(), 50);
        assert_eq!(BundlePriority::Normal.code(), 100);
        assert_eq!(BundlePriority::Expedited.code(), 200);
    }

    #[test]
    fn priority_classification_clamps_legacy_values() {
        assert_eq!(BundlePriority::from_code(0), BundlePriority::Bulk);
        assert_eq!(BundlePriority::from_code(50), BundlePriority::Bulk);
        assert_eq!(BundlePriority::from_code(100), BundlePriority::Normal);
        assert_eq!(BundlePriority::from_code(200), BundlePriority::Expedited);
        assert_eq!(BundlePriority::from_code(255), BundlePriority::Expedited);
    }

    #[test]
    fn flags_map_to_priority_bands() {
        let sos = Flags::default().with(Flags::HIGH_PRIORITY_SOS);
        let ack = Flags::default().with(Flags::REQUIRES_ACK);
        assert_eq!(BundlePriority::from_flags(sos), BundlePriority::Expedited);
        assert_eq!(BundlePriority::from_flags(ack), BundlePriority::Normal);
        assert_eq!(
            BundlePriority::from_flags(Flags::default()),
            BundlePriority::Bulk
        );
    }

    #[test]
    fn status_roundtrips() {
        for status in [
            BundleStatus::Pending,
            BundleStatus::InTransit,
            BundleStatus::Delivered,
            BundleStatus::Expired,
        ] {
            assert_eq!(BundleStatus::from_code(status.code()), status);
        }
    }
}
