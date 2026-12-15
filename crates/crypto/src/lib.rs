//! Cryptographic identity and the sealed-sender envelope.
//!
//! Key material here is plain in-process key material. On device, the 32-byte
//! seeds are wrapped by a non-exportable AES key held in Android Keystore /
//! iOS Secure Enclave (see README); the Secure Enclave itself cannot hold
//! Ed25519 or X25519 keys, so it wraps rather than owns them.

pub mod identity;
pub mod sealed;
pub mod presence;
pub mod provision;
pub mod custody;
