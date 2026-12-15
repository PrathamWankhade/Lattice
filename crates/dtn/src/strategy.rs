//! Pluggable forwarding strategies.
//!
//! The router keeps the mechanics (dedup, expiry, quota, Bloom anti-entropy) and
//! delegates *which* bundle to offer a peer to a strategy. All three strategies
//! operate on the same sealed-sender frame: a relay never learns the source, so
//! scoring uses the destination hint, the bundle priority and the peer's
//! observed delivery predictability.

use mesh_protocol::bundle::BundlePriority;
use mesh_protocol::ids::DestHint;
use mesh_store::model::{NeighborRecord, StoredBundle};

/// Strategy selected by configuration or the FFI.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum StrategyKind {
    /// Flood the mesh with every bundle the peer is missing.
    Epidemic,
    /// Hand out a bounded number of copies, then wait for a direct encounter.
    SprayAndWait,
    /// Prefer peers with a high observed delivery predictability.
    Prophet,
}

impl StrategyKind {
    pub const fn name(self) -> &'static str {
        match self {
            Self::Epidemic => "epidemic",
            Self::SprayAndWait => "spray-and-wait",
            Self::Prophet => "prophet",
        }
    }

    pub fn from_name(name: &str) -> Option<Self> {
        match name.trim().to_ascii_lowercase().as_str() {
            "epidemic" | "flood" => Some(Self::Epidemic),
            "spray" | "spray-and-wait" | "spray_and_wait" => Some(Self::SprayAndWait),
            "prophet" => Some(Self::Prophet),
            _ => None,
        }
    }
}

/// A forwarding decision for one candidate bundle on one link.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct ForwardDecision {
    pub score: f32,
    /// `None` for strategies that do not bound copies.
    pub copies_left: Option<u32>,
    pub direct: bool,
}

pub trait RoutingStrategy: Send {
    fn kind(&self) -> StrategyKind;
    fn decide(
        &self,
        bundle: &StoredBundle,
        peer_hint: DestHint,
        neighbors: &[NeighborRecord],
    ) -> Option<ForwardDecision>;
}

pub fn for_kind(kind: StrategyKind) -> Box<dyn RoutingStrategy> {
    match kind {
        StrategyKind::Epidemic => Box::new(Epidemic),
        StrategyKind::SprayAndWait => Box::new(SprayAndWait::default()),
        StrategyKind::Prophet => Box::new(Prophet::default()),
    }
}

fn direct(bundle: &StoredBundle, peer_hint: DestHint) -> bool {
    bundle.dest_hint == peer_hint
}

fn priority_weight(bundle: &StoredBundle) -> f32 {
    // 0.0 .. 1.0, so priority is a tie-breaker rather than the whole score.
    bundle.priority as f32 / BundlePriority::Expedited.code() as f32
}

/// Flood routing. Always admits a bundle the peer is missing; ordering is by
/// priority, with direct deliveries promoted.
pub struct Epidemic;

impl RoutingStrategy for Epidemic {
    fn kind(&self) -> StrategyKind {
        StrategyKind::Epidemic
    }

    fn decide(
        &self,
        bundle: &StoredBundle,
        peer_hint: DestHint,
        _neighbors: &[NeighborRecord],
    ) -> Option<ForwardDecision> {
        let direct = direct(bundle, peer_hint);
        Some(ForwardDecision {
            score: priority_weight(bundle) + if direct { 10.0 } else { 0.0 },
            copies_left: None,
            direct,
        })
    }
}

/// Spray-and-wait: a bundle gets a small, fixed copy budget. Once spent, only a
/// direct encounter with the destination releases another copy.
pub struct SprayAndWait {
    pub copies: u32,
}

impl Default for SprayAndWait {
    fn default() -> Self {
        Self { copies: 6 }
    }
}

impl RoutingStrategy for SprayAndWait {
    fn kind(&self) -> StrategyKind {
        StrategyKind::SprayAndWait
    }

    fn decide(
        &self,
        bundle: &StoredBundle,
        peer_hint: DestHint,
        _neighbors: &[NeighborRecord],
    ) -> Option<ForwardDecision> {
        let direct = direct(bundle, peer_hint);
        Some(ForwardDecision {
            score: priority_weight(bundle) + if direct { 10.0 } else { 0.0 },
            copies_left: Some(self.copies),
            direct,
        })
    }
}

/// PRoPHET-style routing. Prefers peers observed to be reliable carriers; a
/// direct destination always wins.
pub struct Prophet {
    pub threshold: f32,
}

impl Default for Prophet {
    fn default() -> Self {
        Self { threshold: 0.05 }
    }
}

impl RoutingStrategy for Prophet {
    fn kind(&self) -> StrategyKind {
        StrategyKind::Prophet
    }

    fn decide(
        &self,
        bundle: &StoredBundle,
        peer_hint: DestHint,
        neighbors: &[NeighborRecord],
    ) -> Option<ForwardDecision> {
        if direct(bundle, peer_hint) {
            return Some(ForwardDecision {
                score: 10.0 + priority_weight(bundle),
                copies_left: None,
                direct: true,
            });
        }
        let predictability = neighbors
            .iter()
            .find(|neighbor| neighbor.dest_hint == peer_hint)
            .map(|neighbor| neighbor.delivery_predictability)
            .unwrap_or(0.1);
        let score = predictability * (0.5 + priority_weight(bundle));
        if predictability < self.threshold {
            None
        } else {
            Some(ForwardDecision {
                score,
                copies_left: None,
                direct: false,
            })
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use mesh_protocol::ids::PacketId;

    fn bundle(dest: [u8; 8], priority: u8) -> StoredBundle {
        StoredBundle {
            packet_id: PacketId::new_v7(1),
            dest_hint: DestHint(dest),
            source_hint: DestHint::broadcast(),
            packet_type: 3,
            ttl: 7,
            max_hops: 7,
            hop_count: 0,
            priority,
            status: 0,
            custody: false,
            raw_frame: vec![0u8; 16],
            expires_at: 10_000,
            created_at: 1,
        }
    }

    fn neighbor(hint: [u8; 8], predictability: f32) -> NeighborRecord {
        NeighborRecord {
            peer_id: [1u8; 32],
            dest_hint: DestHint(hint),
            nickname: "peer".into(),
            trust_level: 1,
            last_seen_at: 1,
            last_rssi: -60,
            encounter_count: 3,
            delivery_predictability: predictability,
        }
    }

    #[test]
    fn strategy_names_roundtrip() {
        for kind in [
            StrategyKind::Epidemic,
            StrategyKind::SprayAndWait,
            StrategyKind::Prophet,
        ] {
            assert_eq!(StrategyKind::from_name(kind.name()), Some(kind));
        }
        assert_eq!(StrategyKind::from_name("unknown"), None);
    }

    #[test]
    fn epidemic_always_admits_and_promotes_direct() {
        let strategy = Epidemic;
        let b = bundle([1u8; 8], 50);
        let indirect = strategy.decide(&b, DestHint([2u8; 8]), &[]).unwrap();
        let direct = strategy.decide(&b, DestHint([1u8; 8]), &[]).unwrap();
        assert!(direct.score > indirect.score);
        assert!(direct.direct);
    }

    #[test]
    fn spray_bounds_copies() {
        let strategy = SprayAndWait { copies: 3 };
        let decision = strategy
            .decide(&bundle([1u8; 8], 50), DestHint([2u8; 8]), &[])
            .unwrap();
        assert_eq!(decision.copies_left, Some(3));
    }

    #[test]
    fn prophet_rejects_low_predictability_peers() {
        let strategy = Prophet { threshold: 0.5 };
        let b = bundle([1u8; 8], 50);
        let weak = strategy.decide(&b, DestHint([2u8; 8]), &[neighbor([2u8; 8], 0.2)]);
        assert!(weak.is_none());
        let strong = strategy
            .decide(&b, DestHint([2u8; 8]), &[neighbor([2u8; 8], 0.8)])
            .unwrap();
        assert!(strong.score > 0.0);
        let direct = strategy.decide(&b, DestHint([1u8; 8]), &[]).unwrap();
        assert!(direct.direct);
    }
}
