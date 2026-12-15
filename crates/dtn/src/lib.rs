//! Delay-tolerant routing: store, deduplicate, age, and reconcile bundles.

pub mod convergence;
pub mod duty;
pub mod limiter;
pub mod priority;
pub mod router;
pub mod strategy;

pub use router::{DropReason, IngestOutcome, Router, RouterConfig, RouterError, RouterStats};
pub use strategy::{RoutingStrategy, StrategyKind};
pub use duty::{DutyInput, DutyPlan, PowerMode};
pub use convergence::{ConvergenceLayer, ConvergenceManager, LinkCapabilities, LinkKind};
