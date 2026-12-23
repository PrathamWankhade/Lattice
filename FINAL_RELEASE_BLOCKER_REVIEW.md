# Lattice v2.4.1 — Final Release Blocker Review

**Repository:** `D:\Lattice`
**Branch:** `main`
**Baseline HEAD:** `c37def02e7c0e54adc96684004cbf589824ffd60` (`origin/main` matched baseline before this pass)
**Date:** 2026-12-23

This pass completes the three release blockers requested on top of baseline
`c37def0`: **Finding A** (corrupt-journal recovery without crash loop or bypass),
**Finding B** (verified atomic replacement behavior and failure injection), and
**Finding C** (reconciled, freshly verified test counts and reports).

---

## Fresh Verification This Session

All commands below were executed after the final code/test edit.

| Command | Working directory | Result |
|---------|-------------------|--------|
| `.\gradlew.bat :app:testDebugUnitTest --console=plain` | `D:\Lattice\android` | **BUILD SUCCESSFUL** |
| `.\gradlew.bat :app:assembleDebug --console=plain` | `D:\Lattice\android` | **BUILD SUCCESSFUL** (debug APK assembled) |
| `cargo test -p mesh-store -p mesh-ffi` | `D:\Lattice` | **exit 0 — 61 passed, 0 failed** |

### JVM Unit Tests — Parsed From JUnit XML

| Test class | Tests | Failures | Errors | Skipped |
|------------|------:|---------:|-------:|--------:|
| `mesh.ui.lattice.LatticeBackupFormatTest` | 12 | 0 | 0 | 0 |
| `mesh.ui.lattice.LatticeBackupReliabilityTest` | 32 | 0 | 0 | 0 |
| `mesh.ui.lattice.LatticeProfileFreshnessTest` | 5 | 0 | 0 | 0 |
| `mesh.ui.lattice.LatticeProfileSigningTest` | 3 | 0 | 0 | 0 |
| `mesh.ui.lattice.Pbkdf2Test` | 2 | 0 | 0 | 0 |
| `mesh.ui.lattice.RecoveryCodeTest` | 5 | 0 | 0 | 0 |
| **Total** | **59** | **0** | **0** | **0** |

### Rust Tests — Parsed From Cargo Output

| Target | Passed | Failed | Ignored |
|--------|-------:|-------:|--------:|
| `mesh-ffi` unit tests | 24 | 0 | 0 |
| `mesh-store` unit tests | 37 | 0 | 0 |
| `mesh-store` doc-tests | 0 | 0 | 0 |
| **Total** | **61** | **0** | **0** |

Notes:

- The 3 `unused variable` warnings from `crates/store/src/backup.rs` and
  SQLCipher `ERROR CORE` lines from negative wrong-key tests are pre-existing
  expected/noisy output; all 61 tests passed and cargo exited `0`.
- `adb devices` listed no connected devices and no AVDs were available; no
  Android instrumentation/device tests were executed. See **Not Verified** below.

---

## Finding A — Corrupt Recovery Journals (Blocking, Fail-Closed UI)

### Problem

Baseline `c37def0` already had a three-state `JournalLoadResult`
(`Absent` / `Valid` / `Corrupt`) in storage code, but application loading still
used throwing `OrNull` helpers in several places, and there was no blocking
corrupt-journal screen. Corrupt state could crash on startup or be bypassed by
UI state transitions. Missing vs present-but-unreadable journal states and
wrong-type preference values also needed an explicit, testable contract.

### Implementation

- `android/app/src/main/java/mesh/ui/lattice/LatticeRecoveryState.kt`
  - Added `JournalPreferences` boundary with production
    `SharedPrefsJournalPreferences` using `prefs.contains()` plus raw
    `prefs.all[key]` reads so wrong-type values are observed rather than
    coerced/treated as absent.
  - `PrefsRestoreProgressStorage.load()` and
    `PrefsIdentityRestoreStorage.load()` now return:
    - `Absent` **only** when the key is genuinely missing;
    - `Valid(decoded)` for a valid current-version journal;
    - `Corrupt(reason)` for blank/whitespace, malformed JSON, unsupported
      version, invalid stage, negative timestamp, wrong preference type,
      contained-null/non-string values, or any contains/read exception.
  - Added `JournalLoadOutcome` (`Absent` / `Valid` / `Corrupt`),
    `RecoveryStartupDecision` (`PROCEED` / `AWAIT_RECOVERY` /
    `BLOCK_CORRUPT`), pure startup decision helpers, and non-throwing
    `loadIdentityRestore` / `loadRestoreProgress` outcome helpers.
  - Load paths perform no write, remove, clear, or wipe.
- `android/app/src/main/java/mesh/transport/MeshForegroundService.kt`
  - Startup uses `identityRestoreStartupDecision`:
    - `Absent` → `PROCEED` (normal startup);
    - `Valid` → `AWAIT_RECOVERY` (node startup deferred for recovery UI,
      existing behavior preserved);
    - `Corrupt` → log reason, `stopSelf()`, return **before** Keystore access,
      database key generation, or native node startup.
  - `finishInterruptedIdentityRestore()` remains fail-closed for corrupt
    journals and only resumes a valid `RESTORED` journal with
    `allowGenerateFreshIdentity = false`.
- `android/app/src/main/java/mesh/ui/lattice/RecoveryScreens.kt`
  - Added blocking `CorruptJournalRecoveryScreen(journalType, reason, onRetry)`.
    It offers **only** retry/re-read; it has no dismiss, no manual-recovery
    bypass, no journal clear, no fresh identity, and no wipe action.
- `android/app/src/main/java/mesh/ui/lattice/LatticeApp.kt`
  - Replaced throwing startup helpers with stateful `JournalLoadOutcome`
    values.
  - Corrupt identity **and** corrupt metadata journals show the blocking
    screen and `return` before onboarding or the normal shell.
  - Retry only reloads the journal; it never sets the outcome to `Absent` or
    clears state in memory.
  - Valid interrupted identity recovery (`IdentityRecoveryScreen`) and valid
    incomplete restore retry (`RestoreIncompleteDialog`) are preserved.
  - Outcome state refreshes after identity bookkeeping, restore success, and
    restore failure.
- `android/app/src/main/java/mesh/ui/lattice/MigrationScreen.kt`
  - Uses `JournalLoadOutcome` instead of throwing tracker calls.
  - Corrupt restore-progress journal renders the blocking screen, disables the
    BackHandler path, and returns before the migration UI.
  - Retry only reloads; `RestoreProgressContent` now receives real retry and
    corrupt-retry callbacks; removed broken lambda-state assignments and no-op
    dismiss/bypass handlers.

### Tests Added (7 — all in `LatticeBackupReliabilityTest`)

1. `journalStoragesDistinguishAbsentFromBlankAndWhitespace`
2. `journalStoragesTreatMalformedUnsupportedAndInvalidStageAsCorrupt`
3. `journalStoragesTreatWrongPreferenceTypeAndReadFailuresAsCorrupt`
4. `journalStoragesRoundTripValidProgressAndClearExplicitly`
5. `loadOutcomePreservesAbsentValidCorruptAndNeverClearsCorruptJournal`
6. `corruptIdentityJournalOnColdStartupBlocksBeforeIdentityOrWipeAction`
7. `corruptMetadataJournalOnColdStartupBlocksWithoutClearingJournal`

These cover missing/absent, blank, whitespace, malformed JSON, unsupported
version, invalid stage, wrong preference types (number, boolean, list, map,
contained null), contains/read exceptions, valid round-trip, no writes/removes
on load/retry, startup decision mapping, and both identity and metadata
journals on cold startup.

### Not Verified for Finding A

- Actual Compose UI rendering/clicking on an Android device/emulator was not
  executed (no instrumentation setup, no connected device/AVD).
- The service lifecycle test of `MeshForegroundService.onCreate` on Android was
  not executed; the startup gate is covered by pure decision/storage JVM tests
  plus code-order inspection, not an Android Service runtime test.

---

## Finding B — Atomic File Replacement

### Implementation

- `android/app/src/main/java/mesh/ui/lattice/LatticeBackupIO.kt`
  - Preserved the safe production strategy already present in baseline
    `c37def0` (no destructive delete-then-rename fallback):
    1. Write complete bytes to a UUID-named temp file in the **same directory**
       as the target (same filesystem), with traversal guard on `dir`.
    2. Flush and `FileDescriptor.sync()` the temp file before replacement.
    3. API 26+: `Files.move(tmp, target, ATOMIC_MOVE, REPLACE_EXISTING)`.
       If `AtomicMoveNotSupportedException` is reported, fall back to
       same-directory `File.renameTo`; any other exception fails closed.
    4. API 24–25: same-directory `File.renameTo` (Android POSIX rename).
    5. If replacement returns false/fails, throw `IllegalStateException` and
       never delete or truncate the existing target to force success.
    6. `finally` deletes only the temp file; original target is never cleaned
       up by this helper.
  - Added test seams without changing production behavior:
    `AtomicFileWriteOps` + `writeFileAtomicallyWithOps` for deterministic
    write/interrupt/replace failure injection, and `AtomicReplaceOps` +
    `replaceAtomicallyForApi(..., ops)` for deterministic API-level routing
    and unsupported-atomic-move simulation.
  - Updated KDoc to state both guarantees and limitations.

### Guarantees and Honest Limitations

- **Same-filesystem temp:** enforced by creating the temp in the target
  directory; verified in tests (canonical parent equals restore directory).
- **Data sync before replace:** production write path calls
  `write`, `flush`, and `fd.sync()` before `replace`; test boundary verifies
  complete staged bytes are visible to replacement and a failed write never
  calls replacement.
- **Original preserved on every failure:** verified by failure-injection tests
  for replacement returning false, replacement throwing, unsupported atomic
  move with failed rename, interrupted writes to existing/new targets, and
  non-atomic-move exceptions.
- **No delete-to-rename fallback:** production code only deletes the temporary
  file; tests assert the original target still exists with old bytes and no
  temp files remain.
- **Limitations:** Android/Java offers no portable parent-directory fd fsync,
  so rename durability across sudden power loss is best-effort (process death
  is covered). API 24–25 `renameTo()` atomic replacement depends on the
  filesystem's POSIX rename semantics. If atomic replacement is unsupported or
  fails, the operation fails closed and the original file remains. Real device
  filesystem/provider behavior for API 24–25 and API 26+ was not executed in
  this session.

### Tests Added (5 — all in `LatticeBackupReliabilityTest`)

1. `atomicWriteCreatesNewDestinationAndReplacesExistingWithCompleteContent`
   — new destination, existing replacement, complete bytes, same-directory
   UUID temp, cleanup on success.
2. `atomicWriteFailedReplacementPreservesOriginalBytesAndCleansTemp`
   — replacement returns false and replacement throws; original bytes intact,
   temp cleaned.
3. `atomicWriteInterruptedWritePreservesOriginalAndCleansTemp`
   — interrupted write to existing target keeps old bytes; new target remains
   absent; replacement never called; temp cleaned.
4. `atomicReplacementStrategyPreservesOriginalWhenUnsupportedAndMatchesHostPlatform`
   — API 24/25/26 host-JVM behavior on new/existing targets; never partial
   bytes or a deleted target.
5. `atomicReplacementStrategyRoutesByApiLevelAndFailsClosedWhenUnsupported`
   — API 26 uses atomic move only, API 24–25 use rename only, unsupported
   atomic move falls back to rename, failed fallback returns false without
   deleting the original, other API 26 exception fails closed with no rename,
   and real-file end-to-end unsupported case preserves original bytes and
   cleans temp.

### Not Verified for Finding B

- Android instrumentation tests on API 24–25 and API 26+ real filesystems were
  not run (no connected device/AVD and no `androidTest` source set/deps). JVM
  tests prove control flow, injected failures, and host filesystem behavior,
  not device-specific provider/FS behavior.
- Power-loss durability of the directory entry after rename is not claimed.

---

## Finding C — Test Counts and Report Reconciliation

- Previous reports contained conflicting/stale claims (for example JVM counts
  of 27, 39, and 47; Rust counts of 60 and 61; and a stale statement that
  `LatticeApp` crashed with `IllegalStateException` on corrupt journals).
- Those earlier figures were from different historical snapshots/claims and
  are not used as verification evidence for this pass.
- Authoritative fresh counts for this session:
  - **JVM: 59 passed** (12 format + 32 reliability + 5 profile freshness +
    3 profile signing + 2 PBKDF2 + 5 recovery code; 0 failed/errors/skipped).
  - **Rust: 61 passed** (24 FFI + 37 store; 0 failed/ignored).
  - **Debug build: successful**.
- Baseline `c37def0` source contained 20 reliability tests; this pass adds 12
  (7 journal + 5 atomic) to reach 32, and 47 total JVM tests to 59.
- All four root reports were rewritten consistently:
  `FINAL_RELEASE_BLOCKER_REVIEW.md`, `FINAL_HARDENING_REVIEW.md`,
  `HARDENING_REPORT.md`, `VALIDATION_SUMMARY.md`.

---

## Files Changed This Pass

| File | Change |
|------|--------|
| `android/app/src/main/java/mesh/ui/lattice/LatticeRecoveryState.kt` | Journal boundary, fail-closed type/read handling, outcomes/startup gates |
| `android/app/src/main/java/mesh/transport/MeshForegroundService.kt` | Startup gate uses `identityRestoreStartupDecision`; corrupt blocks before identity/open |
| `android/app/src/main/java/mesh/ui/lattice/LatticeApp.kt` | Blocking corrupt identity/metadata screens; retry-only; no dismiss/bypass; valid recovery preserved |
| `android/app/src/main/java/mesh/ui/lattice/MigrationScreen.kt` | Outcome-based blocking corrupt restore journal; retry callbacks wired |
| `android/app/src/main/java/mesh/ui/lattice/RecoveryScreens.kt` | Retry-only blocking `CorruptJournalRecoveryScreen` |
| `android/app/src/main/java/mesh/ui/lattice/LatticeBackupIO.kt` | Injectable atomic write/replace test seams; guarantees/limits KDoc |
| `android/app/src/test/java/mesh/ui/lattice/LatticeBackupReliabilityTest.kt` | 12 new tests (7 journal + 5 atomic) + fake preferences/ops |
| Four root Markdown reports | Reconciled counts, findings, history, limitations |

No Rust, Gradle wrapper, signing, F9 storage, or unrelated files were changed
in this pass.

---

## Prior/Unverified Context and Restricted Assets

- Prior commits and their artifacts remain in history and were not reverted:
  `9ac5261` (initial reliability fixes), `2d082bd` (prior hardening/wrapper
  update/KeystoreHelper/screenshots), `c37def0` (corrective pass). Claims in
  old reports about those passes are historical and were not independently
  re-executed here except where covered by the fresh commands above.
- Not accessed/modified in this pass: production keystore/signing credentials,
  release APK/artifacts, wrapper files, `KeystoreHelper.kt`, screenshots.
- No production/release build, no v3 signing lineage, no tags or GitHub
  releases were created. `applicationId` remains `mesh.app`. F9 group storage
  schema/encryption/architecture was not touched.
- Delivery: the code, tests, and reports in this pass are committed on `main`
  and pushed to `origin/main` (no tags or GitHub releases).
