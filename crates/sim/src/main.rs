//! Discrete-time DTN simulator.
//!
//! Nodes move (or sit in a chain), meet when within `--radius`, exchange Bloom
//! summaries, and transfer only the bundles the peer is missing. This is the
//! M0 harness: it exercises the real codec, crypto, router and store without a
//! radio, so routing changes can be measured in seconds instead of phone
//! test cycles.

use std::collections::HashSet;

use mesh_crypto::identity::{Identity, PublicIdentity};
use mesh_crypto::sealed::CONTENT_TEXT;
use mesh_dtn::router::{IngestOutcome, Router, RouterConfig};
use mesh_protocol::ids::PacketId;
use mesh_store::memory::MemoryStore;
use rand::{Rng, SeedableRng};
use rand_chacha::ChaCha8Rng;

#[derive(Clone, Copy, Debug)]
enum Scenario {
    Random,
    Chain,
}

struct SimConfig {
    nodes: usize,
    rounds: usize,
    seed: u64,
    scenario: Scenario,
    radius: f64,
    area: f64,
    msg_rate: f64,
    ttl: u8,
    max_frames: usize,
    round_secs: u64,
    offline_rate: f64,
}

struct Node {
    router: Option<Router>,
    public: PublicIdentity,
    pos: (f64, f64),
    online: bool,
}

#[derive(Default)]
struct Metrics {
    generated_ids: HashSet<PacketId>,
    delivered_ids: HashSet<PacketId>,
    latencies: Vec<u64>,
    duplicates: u64,
    frames: u64,
    bytes: u64,
    summary_bytes: u64,
    contacts: u64,
    acks_delivered: u64,
}

impl Metrics {
    fn record_delivery(&mut self, id: PacketId, latency: u64) {
        if self.delivered_ids.insert(id) {
            self.latencies.push(latency);
        }
    }
}

struct SimResult {
    metrics: Metrics,
    avg_store_bundles: f64,
    avg_store_kib: f64,
    avg_bloom_layers: f64,
}

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    if args.iter().any(|a| a == "--help" || a == "-h") {
        print_help();
        return;
    }

    let cfg = SimConfig {
        nodes: arg_usize(&args, "--nodes", 50).max(2),
        rounds: arg_usize(&args, "--rounds", 600).max(1),
        seed: arg_u64(&args, "--seed", 42),
        scenario: match arg_str(&args, "--scenario", "random").as_str() {
            "chain" => Scenario::Chain,
            _ => Scenario::Random,
        },
        radius: arg_f64(&args, "--radius", 150.0),
        area: arg_f64(&args, "--area", 1000.0),
        msg_rate: arg_f64(&args, "--msg-rate", 0.03),
        ttl: arg_u64(&args, "--ttl", 7) as u8,
        max_frames: arg_usize(&args, "--max-frames", 64),
        round_secs: arg_u64(&args, "--round-secs", 30),
        offline_rate: arg_f64(&args, "--offline-rate", 0.0),
    };

    let result = simulate(&cfg);
    report(&cfg, &result);
}

fn simulate(cfg: &SimConfig) -> SimResult {
    let mut rng = ChaCha8Rng::seed_from_u64(cfg.seed);
    let router_config = RouterConfig {
        max_frames_per_sync: cfg.max_frames,
        ..RouterConfig::default()
    };

    let mut nodes: Vec<Node> = Vec::with_capacity(cfg.nodes);
    for i in 0..cfg.nodes {
        let ed = random_seed(&mut rng);
        let x = random_seed(&mut rng);
        let identity = Identity::from_seeds(ed, x);
        let public = identity.public();
        let pos = match cfg.scenario {
            Scenario::Chain => (i as f64 * cfg.radius * 0.8, 0.0),
            Scenario::Random => (rng.gen::<f64>() * cfg.area, rng.gen::<f64>() * cfg.area),
        };
        nodes.push(Node {
            router: Some(Router::new(
                identity,
                Box::new(MemoryStore::new()),
                router_config.clone(),
            )),
            public,
            pos,
            online: true,
        });
    }

    let mut metrics = Metrics::default();
    let start = 1_700_000_000u64;

    for round in 0..cfg.rounds {
        let now = start + round as u64 * cfg.round_secs;

        // Churn: toggle a node offline/online with the configured probability.
        if cfg.offline_rate > 0.0 {
            for node in &mut nodes {
                if rng.gen::<f64>() < cfg.offline_rate {
                    node.online = !node.online;
                }
            }
        }

        // Random-walk mobility.
        if matches!(cfg.scenario, Scenario::Random) {
            for node in &mut nodes {
                node.pos.0 = (node.pos.0 + rng.gen_range(-1.0..1.0) * 15.0).rem_euclid(cfg.area);
                node.pos.1 = (node.pos.1 + rng.gen_range(-1.0..1.0) * 15.0).rem_euclid(cfg.area);
            }
        }

        // Generate traffic.
        for i in 0..cfg.nodes {
            if !nodes[i].online || rng.gen::<f64>() >= cfg.msg_rate {
                continue;
            }
            let j = rng.gen_range(0..cfg.nodes);
            if j == i {
                continue;
            }
            let recipient = nodes[j].public;
            let body_len = rng.gen_range(24..240);
            let mut body = vec![0u8; body_len];
            rng.fill(&mut body[..]);

            // IDs come from the seeded RNG, not the OS, so a given `--seed`
            // reproduces the same run exactly.
            let packet_id = {
                let mut bytes = [0u8; 16];
                rng.fill(&mut bytes);
                bytes[6] = (bytes[6] & 0x0f) | 0x70;
                bytes[8] = (bytes[8] & 0x3f) | 0x80;
                PacketId(bytes)
            };

            let frame = {
                let router = nodes[i].router.as_ref().expect("router present");
                router.compose_direct_with_id(&recipient, &body, packet_id, now, cfg.ttl, true)
            };
            if let Ok(frame) = frame {
                let id = frame.header.packet_id;
                let router = nodes[i].router.as_mut().expect("router present");
                if router.store_frame(&frame, now, 50).unwrap_or(false) {
                    metrics.generated_ids.insert(id);
                }
            }
        }

        // Pairwise contacts.
        for i in 0..cfg.nodes {
            for j in (i + 1)..cfg.nodes {
                if !nodes[i].online || !nodes[j].online {
                    continue;
                }
                let dx = nodes[i].pos.0 - nodes[j].pos.0;
                let dy = nodes[i].pos.1 - nodes[j].pos.1;
                if dx * dx + dy * dy > cfg.radius * cfg.radius {
                    continue;
                }
                metrics.contacts += 1;

                let mut a = nodes[i].router.take().expect("router present");
                let mut b = nodes[j].router.take().expect("router present");
                exchange(&mut a, &mut b, now, cfg.max_frames, &mut metrics);
                nodes[i].router = Some(a);
                nodes[j].router = Some(b);
            }
        }

        // Periodic garbage collection, mirroring the 15-minute device worker.
        if round % 20 == 0 {
            for node in &mut nodes {
                if let Some(router) = node.router.as_mut() {
                    router.maintenance(now);
                }
            }
        }
    }

    let mut bundles = 0usize;
    let mut bytes = 0usize;
    let mut layers = 0usize;
    for node in &nodes {
        if let Some(router) = node.router.as_ref() {
            bundles += router.store.len();
            bytes += router.store.bytes();
            layers += router.sync_summary().bloom.layer_count();
        }
    }
    let n = nodes.len().max(1) as f64;

    SimResult {
        metrics,
        avg_store_bundles: bundles as f64 / n,
        avg_store_kib: bytes as f64 / n / 1024.0,
        avg_bloom_layers: layers as f64 / n,
    }
}

fn exchange(a: &mut Router, b: &mut Router, now: u64, max_frames: usize, metrics: &mut Metrics) {
    let a_summary = a.sync_summary();
    let b_summary = b.sync_summary();
    // Bloom summaries are real airtime: count them, or the byte metric lies.
    let summary_bytes = (a_summary.encoded_len() + b_summary.encoded_len()) as u64;
    metrics.summary_bytes += summary_bytes;
    metrics.bytes += summary_bytes;

    let a_to_b = a
        .frames_for_peer(b.identity.dest_hint(), &b_summary, now, max_frames)
        .unwrap_or_default();
    let b_to_a = b
        .frames_for_peer(a.identity.dest_hint(), &a_summary, now, max_frames)
        .unwrap_or_default();

    for frame in a_to_b {
        metrics.frames += 1;
        metrics.bytes += frame.len() as u64;
        absorb(b.ingest(&frame, now), now, metrics);
    }
    for frame in b_to_a {
        metrics.frames += 1;
        metrics.bytes += frame.len() as u64;
        absorb(a.ingest(&frame, now), now, metrics);
    }
}

fn absorb(outcome: IngestOutcome, now: u64, metrics: &mut Metrics) {
    match outcome {
        IngestOutcome::Delivered { packet_id, message } => {
            if message.content_type == CONTENT_TEXT {
                metrics.record_delivery(packet_id, now.saturating_sub(message.created_at));
            } else {
                metrics.acks_delivered += 1;
            }
        }
        IngestOutcome::Duplicate { .. } => metrics.duplicates += 1,
        IngestOutcome::Stored { .. }
        | IngestOutcome::Dropped { .. }
        | IngestOutcome::Custody { .. }
        | IngestOutcome::StorageFailure { .. } => {}
    }
}

fn report(cfg: &SimConfig, result: &SimResult) {
    let m = &result.metrics;
    let generated = m.generated_ids.len().max(1);
    let delivered = m
        .generated_ids
        .iter()
        .filter(|id| m.delivered_ids.contains(*id))
        .count();
    let ratio = delivered as f64 / generated as f64 * 100.0;

    let mut latencies = m.latencies.clone();
    latencies.sort_unstable();

    let sim_secs = cfg.rounds as u64 * cfg.round_secs;
    let days = (sim_secs as f64 / 86_400.0).max(1e-9);
    let bytes_per_node_day = m.bytes as f64 / cfg.nodes.max(1) as f64 / days;

    println!(
        "scenario={:?} nodes={} rounds={} seed={} radius={}m round={}s",
        cfg.scenario, cfg.nodes, cfg.rounds, cfg.seed, cfg.radius, cfg.round_secs
    );
    println!("contacts={}", m.contacts);
    println!(
        "generated={} delivered={} delivery_ratio={:.1}%",
        m.generated_ids.len(),
        delivered,
        ratio
    );
    println!(
        "latency_secs p50={} p95={} max={}",
        percentile(&latencies, 0.50),
        percentile(&latencies, 0.95),
        latencies.last().copied().unwrap_or(0)
    );
    println!(
        "duplicates={} frames={} bytes={} summary_bytes={} bytes_per_node_day={:.0}",
        m.duplicates, m.frames, m.bytes, m.summary_bytes, bytes_per_node_day
    );
    println!(
        "store avg_bundles={:.1} avg_kib={:.1} avg_bloom_layers={:.2}",
        result.avg_store_bundles, result.avg_store_kib, result.avg_bloom_layers
    );
    println!("acks_delivered={}", m.acks_delivered);
}

fn percentile(sorted: &[u64], q: f64) -> u64 {
    if sorted.is_empty() {
        return 0;
    }
    let index = ((sorted.len() - 1) as f64 * q).round() as usize;
    sorted[index]
}

fn random_seed(rng: &mut impl Rng) -> [u8; 32] {
    let mut seed = [0u8; 32];
    rng.fill(&mut seed);
    seed
}

fn arg_usize(args: &[String], name: &str, default: usize) -> usize {
    arg_str(args, name, &default.to_string())
        .parse()
        .unwrap_or(default)
}

fn arg_u64(args: &[String], name: &str, default: u64) -> u64 {
    arg_str(args, name, &default.to_string())
        .parse()
        .unwrap_or(default)
}

fn arg_f64(args: &[String], name: &str, default: f64) -> f64 {
    arg_str(args, name, &default.to_string())
        .parse()
        .unwrap_or(default)
}

fn arg_str(args: &[String], name: &str, default: &str) -> String {
    args.iter()
        .position(|arg| arg == name)
        .and_then(|index| args.get(index + 1))
        .cloned()
        .unwrap_or_else(|| default.to_string())
}

fn print_help() {
    println!(
        "mesh-sim — DTN routing simulator\n\
         \n\
         Usage: mesh-sim [options]\n\
         \n\
         --nodes <n>          number of virtual nodes (default 50)\n\
         --rounds <n>         simulation rounds (default 600)\n\
         --seed <n>           deterministic RNG seed (default 42)\n\
         --scenario <name>    random | chain (default random)\n\
         --radius <m>         contact radius in metres (default 150)\n\
         --area <m>           square area side in metres (default 1000)\n\
         --msg-rate <f>       per-node message probability per round (default 0.03)\n\
         --ttl <n>            hop budget (default 7)\n\
         --max-frames <n>     frames per contact (default 64)\n\
         --round-secs <n>     simulated seconds per round (default 30)\n\
         --offline-rate <f>   per-node churn probability per round (default 0)\n"
    );
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn chain_delivers_multi_hop() {
        let cfg = SimConfig {
            nodes: 4,
            rounds: 200,
            seed: 7,
            scenario: Scenario::Chain,
            radius: 150.0,
            area: 1000.0,
            msg_rate: 0.5,
            ttl: 7,
            max_frames: 64,
            round_secs: 30,
            offline_rate: 0.0,
        };
        let result = simulate(&cfg);
        assert!(
            !result.metrics.delivered_ids.is_empty(),
            "chain topology should deliver at least one message"
        );
        assert!(result.metrics.contacts > 0);
    }

    #[test]
    fn churn_still_delivers() {
        let cfg = SimConfig {
            nodes: 12,
            rounds: 300,
            seed: 11,
            scenario: Scenario::Random,
            radius: 200.0,
            area: 800.0,
            msg_rate: 0.2,
            ttl: 7,
            max_frames: 64,
            round_secs: 30,
            offline_rate: 0.02,
        };
        let result = simulate(&cfg);
        assert!(!result.metrics.delivered_ids.is_empty());
    }
}
