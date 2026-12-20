# Feature and hardening status

> Status of the published v2.4.0 baseline and the v2.4.1 hardening in source:
> what is implemented, what was verified, and what remains open.

The repository now declares **v2.4.1** (`versionCode 9`). The v2.4.1
code-hardening changes below are in source; **no v2.4.1 release has been
published**, and the published v2.4.0 APK and `update.json` are unchanged.
Lattice has **not** had an independent cryptographic, protocol, FFI, or Android
security review.

## v2.4.1 code hardening (source; not yet published)

| Item | Status | Implementation | Evidence |
| --- | --- | --- | --- |
| Transactional durable delivery and receipts | Implemented | `BundleStore::apply_atomic` applies `StoreOp` batches in one SQLite transaction (and the in-memory backend validates the same conflict gates); delivery, message insert, packet status, authenticated seen-ID, custody, transmission log, queued receipt, receipt confirmation, and local send commit as single units that roll back on storage error or conflict. Router mutators are fallible and restore limiter state on failure; FFI surfaces errors instead of partial success | `mesh-store` 30 tests including `atomic_delivery_rolls_back_as_a_unit_on_late_storage_failure`, `receipt_confirmation_rolls_back_and_commits_atomically`, and `local_send_commit_survives_reopen_and_duplicate_gate_rolls_back`; `mesh-dtn` 28 tests; `mesh-ffi` 21 tests |
| BLE identity privacy | Implemented | The advertising service data is a rotating 12-byte token `BLAKE3("mesh/adv-ephemeral-v2" \|\| dest_hint \|\| process_nonce \|\| epoch)` (five-minute epoch plus a per-process nonce) instead of the stable hint. Android dedupes duplicate links by token within an epoch and reconciles duplicates by authenticated Ed25519 presence identity. Scan results create no placeholder peers, and stale placeholder rows are purged on open | `mesh-ffi` tests `advertising_token_rotates_and_hides_routing_hint` and `scanning_never_creates_placeholder_peers`; `mesh-store` `placeholder_peer_rows_are_purged`; code inspection. No physical BLE radio validation |
| Passphrase-encrypted recovery codes (v2) with legacy v1 import | Implemented | New backups use `lattice-key:v2:pbkdf2-sha256-aes-256-gcm:<iterations>:<salt_hex>:<nonce_hex>:<ciphertext_hex>`: PBKDF2-HMAC-SHA256 (manual `Mac` loop for API 24; default 120,000 iterations, accepted range 10,000–300,000), 16-byte salt, 12-byte nonce, AES-256-GCM with 128-bit tag and AAD `lattice-key:v2`; empty passphrases are rejected. Legacy `lattice-key:v1:<ed_hex>:<x_hex>` remains importable. Clipboard copies are marked sensitive on Android 13+ where supported | `RecoveryCodeTest` 5 tests (round-trip, wrong/null passphrase, scheme/field/tamper/iteration rejection, legacy import, whitespace); emulator v2 backup/restore restored fingerprint `A0BC3206C5E1E1986C364CB6268DB7D6A6B4B73F6ABCC003487852B8F84530A3`; wrong passphrase rejected without changing prefs/data; synthetic v1 code restored and wiped correctly |
| Complete identity-change wipe | Implemented | `IdentityChangeWipe` and `teardownForIdentityChange()` remove `mesh_relay.db` plus `-wal`/`-shm`/`-journal`; clear known and discovered `lattice_`/`mesh_` SharedPreferences and remove `.xml.bak`/`.xml.tmp` sidecars; recursively wipe `filesDir`, `cacheDir`, `externalCacheDir`, and `noBackupFilesDir`; clear wrapped Keystore blobs and delete the wrapping alias (`KeystoreHelper.clearAllWrappedKeys(): Boolean`). Only `lattice_profile/onboarded_v2` is preserved. If the wipe reports a failure, the service refuses to rebuild | Emulator injected stale preference sidecars/files were wiped while `onboarded_v2` was preserved; reset identity generated a fresh fingerprint with no wipe failure/FATAL/UnsatisfiedLink; restoring the saved v2 code succeeded. The wipe path relies on emulator validation rather than JVM unit tests |
| Signed profile revisions and rollback protection | Implemented | Rust signs and verifies canonical `mesh/profile/v1` bytes: `revision_be64`, length-prefixed UTF-8 display name/about, and raw decoded photo bytes; revision must be positive and the signature is 64-byte Ed25519. Local profile saves allocate a monotonic `profile_revision`. Accepted peer state stores `(revision, signature, contentDigest)`, where `contentDigest` is SHA-256 of the canonical bytes; incoming signed profiles are verified before acceptance and must be strictly newer. Unsigned legacy profiles are rejected once any signed revision is stored. Bad signatures, rollback, unsigned downgrade, and history content substitution are rejected | `mesh-ffi` `profile_signatures_verify_and_reject_tampering`; Android JVM `LatticeProfileFreshnessTest` 5 and `LatticeProfileSigningTest` 3; emulator profile save wrote `profile_revision=1` and logged `Broadcasting signed profile rev=1 to 0 stored peers`; v2.4.0 in-place upgrade preserved data and did the same |
| Reassembly quotas and origin binding | Implemented | `ReassemblyLimits` enforces aggregate data plus metadata bytes, per-message metadata caps, 16 pending messages per link peer and 64 globally by default, and binds each partial message to its originating link `PeerId` (a different peer gets `PeerMismatch`). `prune` reclaims data and metadata accounting; FFI derives the origin from the link address | `mesh-protocol` 31 tests including `rejects_fragment_from_a_different_peer_without_touching_pending`, `enforces_per_peer_and_global_message_quotas`, `enforces_aggregate_metadata_cap`, and `prune_reclaims_all_accounting`; `mesh-ffi` 21 tests |
| FFI lifetime, panic, lock, and input hardening | Implemented | All 50 exported `extern "C"` bodies use `ffi_guard` (`catch_unwind`) so panics do not cross the ABI; a poisoned node mutex fails closed through `lock_or_fail!`; borrowed slices are bounded (8 MiB payload input, 64 KiB strings) with pointer/null/overflow checks; output writes and failure paths use overflow-safe helpers; GC eviction failure returns a `u32::MAX` sentinel; profile sign/verify exports were added and Kotlin JNA wrappers guard new calls | `mesh-ffi` 21 tests and inspection of all 50 exports. No sanitizer, fuzz, or independent ABI/FFI audit was run |
| External release-signing configuration | Implemented (build-time gate) | `android/app/build.gradle` requires `lattice.release.{storeFile,storePassword,keyAlias,keyPassword}` Gradle properties or `LATTICE_RELEASE_{STORE_FILE,STORE_PASSWORD,KEY_ALIAS,KEY_PASSWORD}` environment variables. A release task graph fails before work if any value is missing or the configured keystore file does not exist; there is no debug-signing fallback for release builds | Gradle checks: missing configuration failed with an explicit message; nonexistent keystore failed with `Configured release keystore file does not exist`; temporary keystores supplied via Gradle properties and via `LATTICE_RELEASE_*` passed `:app:validateSigningRelease` and were deleted. No release keystore, certificate rotation, release build, or publishing was performed; published v2.4.0 remains debug-signed/debuggable |

## Published v2.4.0 baseline (historical)

> Historical record: counts and results in this section describe the published
> v2.4.0 build. Current v2.4.1 source suites have `mesh-ffi` 21,
> `mesh-protocol` 31, and `mesh-store` 30 tests; see above.

### P0 fixes delivered in 2.4.0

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
| Relay quotas and rate limits | Partial only: per-link token buckets, storage caps/eviction, expiry, and a bounded relay seen cache exist, and v2.4.1 adds bounded reassembly quotas and FFI input bounds. No deployment-grade relay quotas, per-peer rate limits, or abuse controls |
| Reassembly hardening | Bounded per-peer/global message quotas, metadata caps, link-peer origin binding, and prune accounting are implemented in the v2.4.1 source with regression tests. No continuous fuzzing or adversarial resource-exhaustion suite |
| Group membership, epochs, and key rotation | Not implemented. Groups are local O(members) sealed-envelope fan-out lists carrying the full member list; no MLS-style membership, commit ordering, epoch keys, or revocation protocol |
| Capability negotiation | Not implemented; protocol versioning/compatibility is implicit |
| Fuzzing and adversarial testing | Limited unit/regression tests only; no continuous fuzzing harness, sanitizer run, or independent adversarial assessment |
| Physical BLE reliability matrix | Not re-run for v2.4.0 or v2.4.1. The physical Redmi devices were not touched under the requested validation rules; earlier device results remain historical |
| Recovery, migration, and device management | The v2.4.1 source adds passphrase-encrypted v2 recovery codes with legacy v1 import and a complete identity-change wipe (database/sidecars, identity SharedPreferences/sidecars, app-private files/caches, wrapped Keystore blobs and alias, preserving only `onboarded_v2`, and refusing rebuild on wipe failure). Migration covers legacy plaintext DB upgrade on first open. The identity wipe/rebuild is not crash-atomic across stores, and there is no attestation or Keystore-key backup |
| Delivery states | Transport acknowledgements only; delivery states do not prove human read/understanding, and group delivery bars reflect observed acknowledgements. The v2.4.1 source makes delivery/receipt bookkeeping atomic in SQLite but does not change the semantics |
| Profile freshness | The v2.4.1 source signs monotonic profile revisions over canonical `mesh/profile/v1` bytes and rejects rollback, unsigned downgrade after a signed revision, and content substitution. Legacy unsigned profiles remain accepted while no signed revision is stored; there is no key-transparency log or cross-device ordering, and accepted revision state is local SharedPreferences |
| Media transfer | Compact thumbnails and local photos only; no arbitrary file or Wi-Fi bulk transfer |
| Location controls | Opt-in per message with 15-minute live-share cap; opening coordinates hands off to an external maps app |
| Storage cleanup | Identity-change wipe in the v2.4.1 source removes identity-scoped preferences, sidecars, media, caches, and no-backup files. There is no separate selective cache-cleanup or storage-usage UI; normal retention remains bounded relay bundles/seen IDs |
| Notifications | Foreground-service notification and message alerts exist; no push/wake mechanism and no delivery guarantee under Doze/vendor power policy |
| FFI validation | 21 FFI tests plus panic-boundary, poisoned-lock fail-closed, bounded input slices/strings, and overflow-safe output helpers across all 50 exports; public C ABI inputs are not independently fuzzed, sanitizer-tested, or audited |
| Transactions | SQLite delivery, message insert, packet status, seen-ID, custody, transmission-log, receipt-confirmation, and local-send batches commit atomically through `StoreOp`. Profile/group/media/SharedPreferences updates spanning stores and the identity-change wipe/rebuild remain non-atomic |
| Release signing | Release Gradle tasks in the v2.4.1 source require external/private keystore material and fail without it; no debug fallback exists. The published v2.4.0 APK remains debug-signed/debuggable. No release keystore exists in the repository; no certificate rotation, migration plan, or v2.4.1 publishing has been performed |
| Error taxonomy | Errors are surfaced in UI/logs and native calls return failure/null/codes, but there is no formally documented end-to-end error taxonomy |
| Accessibility | Existing Compose UI targets, labels, and theme/motion handling remain; no dedicated accessibility audit or screen-reader test pass was run for 2.4.0 or v2.4.1 |
| Independent security review | Not performed. SQLCipher integration, the vendored `libsqlite3-sys` patch, Keystore lifecycle, recovery v2 KDF/AES-GCM, BLE token derivation, signed profiles, transactions, FFI hardening, and protocol remain unreviewed by an independent party |

## Validation scope and honest limits

- **Published v2.4.0 (historical):** `cargo fmt --all -- --check` and
  `cargo test --workspace` passed (`mesh-crypto` 33, `mesh-dtn` 28, `mesh-ffi`
  18, `mesh-protocol` 27, `mesh-store` 25, plus 2 simulator tests); Android
  `:app:compileDebugKotlin` / `:app:assembleDebug` succeeded. Emulator validation
  on `Pixel_4` x86_64 API 37 covered legacy migration, at-rest ciphertext checks,
  force-stop/relaunch, fail-closed missing seeds, wrong/corrupt DB key, fresh
  install, log scans, and the production in-app update path from a fresh v2.3.0
  install (updater rejection suite not re-run). Details are in
  [Testing and validation](TESTING.md#emulator-validation-for-240).
- **v2.4.1 source:** `cargo fmt --all -- --check` is clean and
  `cargo test --workspace -- --test-threads=4` passed (`mesh-crypto` 33,
  `mesh-dtn` 28, `mesh-ffi` 21, `mesh-protocol` 31, `mesh-sim` 2, `mesh-store`
  30). Android `:app:testDebugUnitTest` passed 13 JVM tests
  (`RecoveryCodeTest` 5, `LatticeProfileFreshnessTest` 5,
  `LatticeProfileSigningTest` 3), and `:app:compileDebugKotlin` /
  `:app:assembleDebug` succeeded with rebuilt JNI libraries for `arm64-v8a`,
  `armeabi-v7a`, and `x86_64` (exports checked with `llvm-nm`). Release-signing
  gate checks are recorded in
  [Testing](TESTING.md#emulator-validation-for-v241-hardening).
- **v2.4.1 emulator validation:** `Pixel_4` x86_64 API 37 (`emulator-5554`)
  only, on the hardening build before the version-only 2.4.1 bump (Gradle build
  and JVM tests were re-run after the bump), covering signed profile save/revision, encrypted v2 backup/restore and
  wrong-passphrase rejection, injected stale pref/file wipe with
  `onboarded_v2` preserved, legacy v1 import, reset and restore, and in-place
  `adb install -r` upgrade from published v2.4.0 with profile/identity/group
  data preserved. Physical phones were not touched.
- Keystore on the emulator fell back to the standard Keystore key (StrongBox
  unavailable), so hardware StrongBox behavior was not exercised.
- Physical-device BLE radio, duplicate-link behavior across advertising epochs,
  vendor background management, battery, and multi-device relay behavior were
  not re-validated for either v2.4.0 or v2.4.1. Emulator
  validation does not establish real BLE radio or background reliability.
- No independent cryptographic, protocol, FFI, or Android security review has
  been performed.
- **No v2.4.1 release has been published.** Source declares 2.4.1 /
  `versionCode 9`; published v2.4.0 assets are untouched and remain
  debug-signed/debuggable. Release tasks in the v2.4.1 source require external
  private keystore material; no release keystore, certificate rotation or
  migration, v2.4.1 release build, or publishing has been performed. Any
  v2.4.1 release or signing-certificate change needs explicit user confirmation
  and, for a certificate change, a migration plan for existing debug-signed
  installs.
