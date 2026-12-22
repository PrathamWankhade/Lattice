//! Persistence for the DTN relay queue and local chat history.
//!
//! `MemoryStore` is the simulator backend. `sqlite::SqliteStore` is the
//! production backend, compiled with bundled SQLCipher + LibTomCrypt (no
//! OpenSSL or system SQLite required).

pub mod backup;
pub mod memory;
pub mod model;
pub mod sqlite;

pub use model::{
    BundleStore, NeighborRecord, StoreError, StoredBundle, TransmissionAction, TransmissionEntry,
};
