# Lattice v2.4.1 Hardening Report

**Branch:** `main`
**Baseline HEAD:** `c37def02e7c0e54adc96684004cbf589824ffd60`
**Date:** 2026-12-23

This report covers the release-blocker hardening pass on top of baseline
`c37def0`. It replaces stale/inconsistent counts and claims in earlier
versions of this file.

---

## Fresh Verification

Executed after the final edit, from the repository workspace:

| Command | Working directory | Result |
|---------|-------------------|--------|
| `.\gradlew.bat :app:testDebugUnitTest --console=plain` | `D:\Lattice\android` | **BUILD SUCCESSFUL** — 59 JVM tests passed |
| `.\gradlew.bat :app:assembleDebug --console=plain` | `D:\Lattice\android` | **BUILD SUCCESSFUL** — debug APK assembled |
| `cargo test -p mesh-store -p mesh-ffi` | `D:\Lattice` | **exit 0** — 61 Rust tests passed |

### Verified Test Breakdown

```
JVM (:app:testDebugUnitTest, parsed from JUnit XML)
  LatticeBackupFormatTest            12 passed
  LatticeBackupReliabilityTest       32 passed
  LatticeProfileFreshnessTest         5 passed
  LatticeProfileSigningTest           3 passed
  Pbkdf2Test                          2 passed
  RecoveryCodeTest                    5 passed
  -------------------------------------------------
  Total                              59 passed
  Failures 0 | Errors 0 | Skipped 0

Rust (cargo test -p mesh-store -p mesh-ffi)
  mesh-ffi unit tests                24 passed
  mesh-store unit tests              37 passed
  mesh-store doc-tests                0 tests
  -------------------------------------------------
  Total                              61 passed
  Failed 0 | Ignored 0
```

Cargo warnings (3 unused variables in `crates/store/src/backup.rs`) and
SQLCipher `ERROR CORE` output from negative wrong-key tests are pre-existing
noise; no test failed and cargo exited `0`.

---

## Implementation Changes This Pass

### 1. Corrupt Recovery Journals — Fail-Closed Blocking UI

**Problem at baseline:** storage had `JournalLoadResult`, but callers still
used throwing `OrNull` helpers; there was no blocking corrupt-journal screen;
corrupt state needed deterministic handling for wrong-type/read failures, and
UI flows could crash or bypass corrupt state.

**Changes:**

| File | Details |
|------|---------|
| `LatticeRecoveryState.kt` | Added testable `JournalPreferences` boundary with production `SharedPrefsJournalPreferences` (`contains()` + raw `all[key]` read). `PrefsRestoreProgressStorage` / `PrefsIdentityRestoreStorage` now return `Absent` only for genuinely missing keys and `Corrupt` for blank/whitespace, malformed/unsupported version, invalid stage, negative timestamp, wrong type, contained null/non-string, and contains/read exceptions. Added `JournalLoadOutcome`, `RecoveryStartupDecision`, pure startup gates, and non-throwing `loadIdentityRestore` / `loadRestoreProgress` outcome helpers. Loads never write/remove/clear. |
| `MeshForegroundService.kt` | `onCreate` uses `identityRestoreStartupDecision`: `PROCEED` on absent, `AWAIT_RECOVERY` on valid (defer node startup for existing recovery UI), `BLOCK_CORRUPT` on corrupt (log + `stopSelf()` + return before Keystore, DB key generation, or `openNode`). `finishInterruptedIdentityRestore()` keeps corrupt → false, absent → true, valid `RESTORED` → resume with `allowGenerateFreshIdentity=false`. |
| `RecoveryScreens.kt` | Added blocking `CorruptJournalRecoveryScreen(journalType, reason, onRetry)` with retry/re-read only; no dismiss/manual bypass, no clear, no fresh identity, no wipe. |
| `LatticeApp.kt` | Startup loads outcomes into state; corrupt identity and corrupt metadata journals render the blocking screen and return before onboarding/shell. Retry only reloads; no onDismiss setting outcome to `Absent`. Valid `IdentityRecoveryScreen` and valid `RestoreIncompleteDialog` retry preserved. Outcome refreshed after bookkeeping/restore success/failure. |
| `MigrationScreen.kt` | Uses outcomes; corrupt restore progress renders blocking screen, disables BackHandler bypass, returns before migration UI. Removed broken lambda state and no-op callbacks; `RestoreProgressContent` receives real retry/corrupt callbacks; valid retry card kept. |

### 2. Atomic File Replacement — Testable Proof Without Changing Safe Strategy

**Problem:** baseline `c37def0` already had the safe production strategy (no
delete-target fallback), but deterministic failure-injection/API-routing proof
was missing and docs overclaimed device-level verification.

**Changes in `LatticeBackupIO.kt`:**

- Added `AtomicFileWriteOps` + `writeFileAtomicallyWithOps` seam for
  deterministic write interruption and replacement failure tests.
- Added `AtomicReplaceOps` + `replaceAtomicallyForApi(..., ops)` seam for
  deterministic API-level routing and unsupported-atomic-move simulation.
- Preserved production behavior:
  - same-directory UUID temp file (same filesystem) + traversal guard;
  - write complete bytes + flush + `FileDescriptor.sync()` before replacement;
  - API 26+: `Files.move(tmp, target, ATOMIC_MOVE, REPLACE_EXISTING)`, only
    `AtomicMoveNotSupportedException` falls back to same-directory
    `renameTo`; other exceptions fail closed;
  - API 24–25: same-directory `File.renameTo` (Android POSIX rename);
  - never delete/truncate existing target to make rename succeed;
  - failure throws `IllegalStateException` preserving original; `finally`
    deletes only the temp file.
- Documented honest limits: no portable parent-directory fd fsync (power-loss
  rename durability best-effort; process-death covered); `renameTo` relies on
  filesystem POSIX rename semantics; unsupported/failed replacement fails
  closed; actual API 24–25 / API 26+ Android device tests not run.

### 3. Test Additions in `LatticeBackupReliabilityTest.kt`

Baseline `c37def0` had 20 reliability tests. This pass adds **12** (total 32):

**Journal (7):**
1. `journalStoragesDistinguishAbsentFromBlankAndWhitespace`
2. `journalStoragesTreatMalformedUnsupportedAndInvalidStageAsCorrupt`
3. `journalStoragesTreatWrongPreferenceTypeAndReadFailuresAsCorrupt`
4. `journalStoragesRoundTripValidProgressAndClearExplicitly`
5. `loadOutcomePreservesAbsentValidCorruptAndNeverClearsCorruptJournal`
6. `corruptIdentityJournalOnColdStartupBlocksBeforeIdentityOrWipeAction`
7. `corruptMetadataJournalOnColdStartupBlocksWithoutClearingJournal`

**Atomic replacement (5):**
1. `atomicWriteCreatesNewDestinationAndReplacesExistingWithCompleteContent`
2. `atomicWriteFailedReplacementPreservesOriginalBytesAndCleansTemp`
3. `atomicWriteInterruptedWritePreservesOriginalAndCleansTemp`
4. `atomicReplacementStrategyPreservesOriginalWhenUnsupportedAndMatchesHostPlatform`
5. `atomicReplacementStrategyRoutesByApiLevelAndFailsClosedWhenUnsupported`

Added test helpers: `FakeJournalPreferences`, `TestAtomicWriteOps`, temp-name
helpers, and injected `AtomicReplaceOps` recorders/failures.

### 4. Report Reconciliation

`FINAL_RELEASE_BLOCKER_REVIEW.md`, `FINAL_HARDENING_REVIEW.md`,
`HARDENING_REPORT.md`, and `VALIDATION_SUMMARY.md` now agree on:

- baseline `c37def0` and fresh pass date 2026-12-23;
- fresh counts: **59 JVM** and **61 Rust**, 0 failures;
- baseline source had 20 reliability tests/47 JVM total; this pass adds 12;
- prior reported counts (27/39/47/60/61) and old crash-on-corrupt descriptions
  are historical/stale and not verification evidence;
- verified vs unverified scope and restrictions.

---

## Verified vs Prior/Unverified

| Area | Status |
|------|--------|
| Fresh JVM tests (`:app:testDebugUnitTest`) | **Verified** — 59 passed, 0 failed/skipped |
| Fresh Rust tests (`cargo test -p mesh-store -p mesh-ffi`) | **Verified** — 61 passed |
| Fresh debug assemble (`:app:assembleDebug`) | **Verified** — build successful |
| New Finding A/B tests | **Verified executed** in fresh JVM run |
| Android instrumentation/device tests | **Not run** — no `androidTest` source/deps, `adb devices` empty, no AVDs |
| Real API 24–25 and API 26+ filesystem/provider behavior | **Not verified on device**; covered by host-JVM and injected strategy tests |
| Compose rendering and Android Service lifecycle | **Not device-executed**; compile + code review + pure state tests only |
| Production signing / release build / release APK | **Not performed/verified** (restricted) |
| Prior physical BLE/device claims and historical test counts | **Not re-run/re-verified this session** |
| F9 group storage architecture/schema/encryption | **Untouched** (no diffs) |

---

## Historical Commit Context

- `9ac5261` — initial v2.4.1 reliability fixes.
- `2d082bd` — prior hardening commit that included wrapper upgrade,
  `KeystoreHelper.kt`, `MeshForegroundService`, screenshots, and other files;
  these remain in committed history and were not part of this pass's edits.
- `c37def0` — corrective pass with Rust snapshot limits, safe atomic helper,
  `JournalLoadResult`; this pass builds on it.
- Existing wrapper files, `KeystoreHelper.kt`, and screenshots were not
  modified or reverted in this pass.

---

## Restricted Assets and Delivery

- Not accessed/modified in this pass: production keystore/signing
  credentials, release APK artifacts, Gradle wrapper files,
  `KeystoreHelper.kt`, screenshots.
- No production/release build, no v3 signing lineage, no tag, no GitHub
  release. Application ID remains `mesh.app`; F9 group storage is unchanged.
- This pass's code, tests, and reports are committed on `main` and pushed to
  `origin/main`.
