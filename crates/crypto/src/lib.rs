//! Cryptographic identity and the sealed-sender envelope.
//!
//! Key material here is plain in-process key material. On Android the 32-byte
//! Ed25519 and X25519 seeds are persisted in plaintext in the app-private
//! SQLite database; there is no Android Keystore or Secure Enclave wrapping.
//! Anyone who obtains the seeds (database access or a copied recovery code) can
//! impersonate the identity and decrypt messages addressed to it.

pub mod custody;
pub mod identity;
pub mod presence;
pub mod provision;
pub mod sealed;
