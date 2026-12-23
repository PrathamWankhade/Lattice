# Lattice v2.4.1 — Final Hardening Review

**Repository:** `D:\Lattice`
**Branch:** `main`
**Baseline HEAD:** `c37def02e7c0e54adc96684004cbf589824ffd60` (`origin/main` matched baseline before this pass)
**Review date:** 2026-12-23

This document supersedes earlier hardening-review figures/claims. It reports
only what was freshly executed in this pass and clearly separates historical
or unverified statements.

---

## Fresh Verification (Executed After Final Edits)

| Command | Working directory | Result |
|---------|-------------------|--------|
| `.\gradlew.bat :app:testDebugUnitTest --console=plain` | `D:\Lattice\android` | **BUILD SUCCESSFUL — 59 JVM tests, 0 failures/errors/skipped** |
| `.\gradlew.bat :app:assembleDebug --console=plain` | `D:\Lattice\android` | **BUILD SUCCESSFUL — debug APK assembled** |
| `cargo test -p mesh-store -p mesh-ffi` | `D:\Lattice` | **exit 0 — 61 tests passed, 0 failed/ignored** |

### JVM Breakdown (JUnit XML)

| Class | Tests | Fail | Error | Skipped |
|-------|------:|-----:|------:|--------:|
| `LatticeBackupFormatTest` | 12 | 0 | 0 | 0 |
| `LatticeBackupReliabilityTest` | 32 | 0 | 0 | 0 |
| `LatticeProfileFreshnessTest` | 5 | 0 | 0 | 0 |
| `LatticeProfileSigningTest` | 3 | 0 | 0 | 0 |
| `Pbkdf2Test` | 2 | 0 | 0 | 0 |
| `RecoveryCodeTest` | 5 | 0 | 0 | 0 |
| **Total** | **59** | **0** | **0** | **0** |

### Rust Breakdown (Cargo output)

- `mesh-ffi` unit tests: **24 passed**
- `mesh-store` unit tests: **37 passed**
- `mesh-store` doc-tests: **0 tests**
- **Total: 61 passed**, 0 failed, 0 ignored.

Cargo emitted three pre-existing unused-variable warnings in
`crates/store/src/backup.rs` and expected SQLCipher negative-test error log
lines; tests all passed and cargo exited `0`.

---

## Findings Status

| # | Finding | Status this pass | Evidence / Files |
|---|---------|------------------|------------------|
| 1 | Rust snapshot aggregate memory limits — enforce `MAX_SNAPSHOT_BYTES` before allocation, overflow-safe arithmetic, reject oversized during DB iteration | **Existing committed fix; verified by fresh Rust run** (no Rust edits this pass) | `crates/store/src/backup.rs`; fresh `mesh-store` 37 tests incl. `snapshot_export_rejects_aggregate_oversize_before_allocation` |
| 2 | Atomic file replacement on Android — preserve original on every failure, never delete target to force rename, same-dir synced temp, owned cleanup | **Verified/hardened this pass** (baseline production strategy preserved; added injectable seams and failure tests) | `LatticeBackupIO.kt`, `LatticeBackupReliabilityTest.kt` (5 new atomic tests) |
| 3 | Bounded stream reader zero-read guard — reject stalled reads with stable `DAMAGED` error | **Existing committed fix; verified by fresh JVM run** (unchanged this pass) | `LatticeBackupIO.kt`; existing input-reader tests passed in fresh run |
| 4 | Recovery journal corruption — preserve Absent/Valid/Corrupt, corrupt is blocking/no crash loop/no bypass/no auto fresh identity or wipe | **Fixed/completed this pass** | `LatticeRecoveryState.kt`, `MeshForegroundService.kt`, `LatticeApp.kt`, `MigrationScreen.kt`, `RecoveryScreens.kt`; 7 new journal tests |
| 5 | Temporary-file naming — negative timestamp and UUID tokens in cleanup | **Existing committed fix; verified by fresh JVM run** (unchanged this pass) | `LatticeBackupIO.kt`; existing temp-cleanup test passed |
| 6 | Test-count and report reconciliation | **Fixed this pass** | Four root reports rewritten with fresh counts and verified/unverified separation |

---

## Finding 4 (Corrupt Journals) — Verified Behavior

- Storage contract (`JournalPreferences` boundary):
  - Missing key → `Absent`.
  - Present blank/whitespace, malformed JSON, unsupported version, invalid
    stage, negative timestamp, wrong preference type (number/boolean/list/map/
    contained null), or contains/read exception → `Corrupt(reason)`.
  - Valid current journal → `Valid(value)`.
  - Loading never writes, removes, or clears any journal.
- Startup gates:
  - `identityRestoreStartupDecision`: `Absent` → `PROCEED`;
    `Valid` → `AWAIT_RECOVERY`; `Corrupt` → `BLOCK_CORRUPT`.
  - `restoreProgressStartupDecision`: same mapping for metadata restore
    progress outcomes.
- `MeshForegroundService.onCreate`:
  - Corrupt identity journal logs, calls `stopSelf()`, and returns before
    Keystore access, database-key generation, or node open — no fresh identity
    and no wipe.
  - Valid interrupted identity journal still defers node startup for
    `IdentityRecoveryScreen`.
  - `finishInterruptedIdentityRestore()` preserves fail-closed handling:
    absent → true, corrupt → false, valid `RESTORED` resumes with
    `allowGenerateFreshIdentity = false`.
- UI:
  - `LatticeApp` shows retry-only `CorruptJournalRecoveryScreen` and returns
    before onboarding/shell for either corrupt identity or corrupt metadata
    journals.
  - `MigrationScreen` blocks on corrupt restore progress, disables BackHandler
    bypass, and returns before migration UI.
  - `CorruptJournalRecoveryScreen` has no dismiss/manual bypass, no clear, no
    wipe, and no identity generation; retry only re-reads.
  - Valid interrupted identity recovery and valid incomplete metadata restore
    retry remain available.

### Journal Test Coverage Added (7)

- `journalStoragesDistinguishAbsentFromBlankAndWhitespace`
- `journalStoragesTreatMalformedUnsupportedAndInvalidStageAsCorrupt`
- `journalStoragesTreatWrongPreferenceTypeAndReadFailuresAsCorrupt`
- `journalStoragesRoundTripValidProgressAndClearExplicitly`
- `loadOutcomePreservesAbsentValidCorruptAndNeverClearsCorruptJournal`
- `corruptIdentityJournalOnColdStartupBlocksBeforeIdentityOrWipeAction`
- `corruptMetadataJournalOnColdStartupBlocksWithoutClearingJournal`

---

## Finding 2 (Atomic Replacement) — Guarantees, Tests, Limits

Production behavior (`LatticeBackupFiles.writeFileAtomically`):

1. Validates `dir` and target canonical parent; writes complete bytes to a
   UUID temp file in the same directory/filesystem as the target.
2. Flushes and calls `FileDescriptor.sync()` before replacement.
3. API 26+: `Files.move(tmp, target, ATOMIC_MOVE, REPLACE_EXISTING)`. Only
   when the provider reports `AtomicMoveNotSupportedException` does it fall
   back to same-directory `File.renameTo`; other exceptions return failure.
4. API 24–25: same-directory `File.renameTo`.
5. Replacement failure throws `IllegalStateException`; the existing target is
   never deleted/truncated to force success.
6. `finally` deletes only the temp file.

Test seams (`AtomicFileWriteOps`/`writeFileAtomicallyWithOps` and
`AtomicReplaceOps`/`replaceAtomicallyForApi`) were added for deterministic
JVM failure injection and API routing tests.

New atomic tests (5):

- `atomicWriteCreatesNewDestinationAndReplacesExistingWithCompleteContent`
- `atomicWriteFailedReplacementPreservesOriginalBytesAndCleansTemp`
- `atomicWriteInterruptedWritePreservesOriginalAndCleansTemp`
- `atomicReplacementStrategyPreservesOriginalWhenUnsupportedAndMatchesHostPlatform`
- `atomicReplacementStrategyRoutesByApiLevelAndFailsClosedWhenUnsupported`

Limitations:

- No parent-directory fd fsync is available portably; rename durability across
  sudden power loss is best-effort (process-death safety is covered).
- API 24–25 `renameTo` atomic replacement relies on Android POSIX filesystem
  semantics; unsupported/failed replacement fails closed.
- Real Android API 24–25 and API 26+ filesystem/provider tests were not run;
  available verification is host-JVM plus injected strategy simulation.

---

## Verified vs Prior/Unverified

### Verified in this session

- Fresh JVM run: 59 tests passed, 0 failures/errors/skipped.
- Fresh Cargo run: 61 tests passed (24 FFI + 37 store).
- Fresh debug assemble: `BUILD SUCCESSFUL`; debug APK produced.
- New Finding A/B code compiles in app and unit-test targets.
- Source of all tests newly added in this pass is present and executed in the
  successful fresh run.

### Prior-reported / not re-verified this session

- Earlier reports cited inconsistent JVM counts (27, 39, 47) and described
  corrupt journals throwing `IllegalStateException` as expected UI behavior;
  those claims are stale/superseded by this pass. Baseline `c37def0` source
  had 20 reliability tests (47 total JVM tests in source); this pass adds 12,
  yielding 59 fresh-passing tests.
- Prior device/emulator and physical BLE validation claims were not re-run.
- `adb devices` had no connected devices; no AVDs were listed; no
  `androidTest` source set/dependencies exist. Instrumentation tests are not
  claimed.
- Android service lifecycle/Compose runtime rendering of corrupt screens was
  not executed on-device; verified by compile, code inspection, and pure
  state/storage JVM tests.

---

## Restricted Assets and Scope

- This pass modified only the seven Kotlin files listed below and the four
  root Markdown reports.
- Not accessed or modified in this pass: production keystore/signing
  credentials, release APK artifacts, Gradle wrapper files,
  `KeystoreHelper.kt`, screenshots. Existing prior commits (`2d082bd` wrapper
  upgrade/KeystoreHelper/screenshots, `c37def0` corrective pass) remain in
  history and were not reverted.
- `applicationId` remains `mesh.app`; no v3 signing lineage; no F9 storage
  schema/encryption/architecture changes; no release build, tags, or GitHub
  releases.
- Delivery: committed on `main` and pushed to `origin/main` (no tags/releases).

### Files Changed in This Pass

- `android/app/src/main/java/mesh/ui/lattice/LatticeRecoveryState.kt`
- `android/app/src/main/java/mesh/transport/MeshForegroundService.kt`
- `android/app/src/main/java/mesh/ui/lattice/LatticeApp.kt`
- `android/app/src/main/java/mesh/ui/lattice/MigrationScreen.kt`
- `android/app/src/main/java/mesh/ui/lattice/RecoveryScreens.kt`
- `android/app/src/main/java/mesh/ui/lattice/LatticeBackupIO.kt`
- `android/app/src/test/java/mesh/ui/lattice/LatticeBackupReliabilityTest.kt`
- `FINAL_RELEASE_BLOCKER_REVIEW.md`
- `FINAL_HARDENING_REVIEW.md`
- `HARDENING_REPORT.md`
- `VALIDATION_SUMMARY.md`
