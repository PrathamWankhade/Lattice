# Feature and hardening status (v2.4.0)

> What the v2.4.0 Security & Reliability Release implements, what was verified,
> and which P1/P2 items remain open.

This page records the security hardening status for **Lattice v2.4.0**
(`versionCode 8`). It distinguishes implemented and tested behavior from partial
mitigations and unimplemented protocol work. Lattice has **not** had an
independent cryptographic, protocol, or Android security review.

## P0 fixes delivered in 2.4.0

| Item | Status | Implementation | Evidence |
| --- | --- | --- | --- |
| Whole-database encryption at rest | Implemented | Bundled SQLCipher + LibTomCrypt via vendored `libsqlite3-sys 0.40.0`; random 256-bit raw key supplied with `PRAGMA key = "x'...'"`; `verify_sqlcipher` refuses opens if `PRAGMA cipher_version` is empty; WAL/journal encrypted; `temp_store=MEMORY` | `mesh-store` tests (25 pass) include plaintext migration and at-rest DB/WAL scans; emulator migration and fresh-install pulls found no SQLite header, seeds, peer names, or message bodies in DB/WAL/SHM; unkeyed SQLite open fails |
| Protected identity private keys | Implemented | Ed25519/X25519 seeds are wrapped by Android Keystore AES-256-GCM (StrongBox on API 28+ when available, TEE/software fallback) and stored as app-private blobs; seeds never enter the database. Fresh install generates/wraps seeds before opening the DB; legacy migration captures/wraps seeds then clears legacy columns; reset/restore wipes blobs and deletes the Keystore alias | `mesh-store` migration-clearing test; `mesh-ffi` fail-closed and first-run seed-export tests (18 pass); emulator migration/fresh-install/force-stop/fail-closed runs in [Testing](TESTING.md#emulator-validation-for-240) |
| Database key protection | Implemented | Random 256-bit DB key wrapped by the same Keystore AES-GCM key as a 60-byte blob (12-byte IV + 32-byte ciphertext + 16-byte tag) in app-private SharedPreferences; unwrapped into memory only for native open and zeroed after use | Emulator Keystore XML check; wrong/corrupt-key launch failed closed with Keystore `VERIFICATION_FAILED` and native open failure; `mesh-store` wrong-key tests |
| No plaintext message bodies or secrets in logs | Implemented | Android logging and Rust output audited; bodies/seeds removed, remaining diagnostics carry IDs, sender keys, lengths, counts, and lifecycle events | Code audit plus emulator `logcat` scans during migration, restart, and failure paths; no message bodies or seeds observed |
| Packet-ID poisoning / replay dedup | Implemented (bounded window) | Destinations commit `seen_packets` only after authentication; malformed, unauthenticated, and expired frames do not suppress a later valid packet with the same ID; relays use a bounded temporary in-memory seen-ID cache (`relay_seen_limit = 4096`, `relay_seen_ttl_secs = 3600`, expiry checked first, never persisted) | `mesh-dtn` tests (28 pass) cover dropped unauthenticated packets, malformed/expired frames, bounded temporary relay cache, and relay forwarding |
| Bounded per-peer BLE outbound queues (first pass) | Implemented | Per-peer outbound queue uses `Channel(128)` to apply backpressure instead of unbounded growth | Code inspection and Android compile/assemble; not load-tested on physical BLE links |

## P1/P2 items still open

| Area | Current status |
| --- | --- |
| Forward secrecy / X3DH + Double Ratchet | Not implemented. Messages use the recipient's static X25519 key; there is no session ratchet or post-compromise security |
| Relay quotas and rate limits | Partial only: per-link token buckets, storage caps/eviction, expiry, and bounded relay seen cache exist. No deployment-grade relay quotas, per-peer rate limits, or abuse controls |
| Reassembly hardening | Basic fragmentation/reassembly and a large-payload round-trip test exist; no adversarial reassembly/fuzz suite or memory/CPU hardening beyond current bounds |
| Group membership, epochs, and key rotation | Not implemented. Groups are local O(members) sealed-envelope fan-out lists carrying the full member list; no MLS-style membership, commit ordering, epoch keys, or revocation protocol |
| Capability negotiation | Not implemented; protocol versioning/compatibility is implicit |
| Fuzzing and adversarial testing | Limited unit/regression tests only; no continuous fuzzing harness or independent adversarial assessment |
| Physical BLE reliability matrix | Not re-run for 2.4.0. The physical Redmi devices were not touched under the requested validation rules; earlier device results remain historical |
| Recovery, migration, and device management | Recovery codes and destructive restore exist; migration covers legacy plaintext DB upgrade on first open. Multi-store operations are not atomic, restore/reset has a crash window, and there is no attestation or Keystore-key backup |
| Delivery states | Transport acknowledgements only; delivery states do not prove human read/understanding, and group delivery bars reflect observed acknowledgements |
| Media transfer | Compact thumbnails and local photos only; no arbitrary file or Wi-Fi bulk transfer |
| Location controls | Opt-in per message with 15-minute live-share cap; opening coordinates hands off to an external maps app |
| Storage cleanup | Relay bundles/seen IDs use bounded retention/pruning; local SharedPreferences/media are not included in the identity wipe and there is no full local-cache scrub UI |
| Notifications | Foreground-service notification and message alerts exist; no push/wake mechanism and no delivery guarantee under Doze/vendor power policy |
| FFI validation | 18 FFI tests cover fragmentation, custody, sync, provisioning, identity restore/export, and fail-closed open; public C ABI inputs are not independently fuzzed or audited |
| Transactions | SQLite WAL handles normal crashes, but profile/group/media/database updates span stores and are not atomic |
| Error taxonomy | Errors are surfaced in UI/logs and native calls return failure/null, but there is no formally documented end-to-end error taxonomy |
| Accessibility | Existing Compose UI targets, labels, and theme/motion handling remain; no dedicated accessibility audit or screen-reader test pass was run for 2.4.0 |
| Independent security review | Not performed. SQLCipher integration, the vendored `libsqlite3-sys` patch, Keystore lifecycle, and protocol remain unreviewed by an independent party |

## Validation scope and honest limits

- Automated validation: `cargo fmt --all -- --check` and `cargo test --workspace`
  passed (`mesh-crypto` 33, `mesh-dtn` 28, `mesh-ffi` 18, `mesh-protocol` 27,
  `mesh-store` 25, plus 2 simulator tests); Android
  `:app:compileDebugKotlin` / `:app:assembleDebug` succeeded.
- Emulator validation: `Pixel_4` x86_64 API 37 only, covering legacy migration,
  at-rest ciphertext checks, force-stop/relaunch, fail-closed missing seeds,
  wrong/corrupt DB key, fresh install, log scans, and the production in-app
  update path from a fresh v2.3.0 install (updater rejection suite not re-run).
  Details are in [Testing and validation](TESTING.md#emulator-validation-for-240).
- Keystore on the emulator fell back to the standard Keystore key (StrongBox
  unavailable), so hardware StrongBox behavior was not exercised.
- Physical-device BLE radio, vendor background management, battery, and
  multi-device relay behavior were not re-validated for 2.4.0.
- The release APK is debug-signed and debuggable (`run-as` works); treat it as a
  development build, not a hardened production distribution.
