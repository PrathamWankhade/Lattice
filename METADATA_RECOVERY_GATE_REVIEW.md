# Lattice v2.4.1 — Metadata Recovery Service Gate Review

**Repository:** `D:\Lattice`  
**Branch:** `main`  
**Starting HEAD:** `8abcfec307b39c017927b85328b6fc4c038c8014`  
**Starting Git status:** clean (no modified, staged, or untracked files)  
**Date:** 2026-12-23

---

## Root Cause

`MeshForegroundService.onCreate()` gated startup on the identity restore journal
only. `restoreProgressStartupDecision()` existed in `LatticeRecoveryState.kt`
but was never consulted by the service. As a result, a corrupt metadata
restore-progress journal was blocked by the Compose recovery UI, while
`MeshForegroundService` could still:

- obtain or generate the database encryption key through `KeystoreHelper`,
- call `openNode()` and initialize the native mesh node,
- set up the GATT server, advertising, and scanning, and
- start background mesh loops.

That split behavior also meant a corrupt metadata journal did not consistently
prevent BLE messaging at service startup.

---

## Implementation

### `android/app/src/main/java/mesh/ui/lattice/LatticeRecoveryState.kt`

- Corrected `restoreProgressStartupDecision`:
  - `Absent` → `PROCEED`
  - `Valid` → `PROCEED` (keeps the node available for the existing
    incomplete-restore retry flow; only corruption blocks startup)
  - `Corrupt` → `BLOCK_CORRUPT`
- Added explicit combined service-startup decision:
  - `MeshServiceStartupDecision` (`PROCEED`, `AWAIT_IDENTITY_RECOVERY`,
    `BLOCK_CORRUPT_IDENTITY`, `BLOCK_CORRUPT_METADATA`)
  - `meshServiceStartupDecision(identity, restoreProgress)`
- Added injectable startup orchestration:
  - `MeshServiceStartupDeps` exposes journal loaders and callbacks for
    database-key initialization, node open, GATT setup, advertising, scanning,
    background loops, message restore, node refresh, stop, and diagnostics.
  - `MeshServiceStartupOutcome` reports `STARTED`,
    `AWAITING_IDENTITY_RECOVERY`, `BLOCKED_CORRUPT_IDENTITY`,
    `BLOCKED_CORRUPT_METADATA`, or `FAILED_OPEN_NODE`.
  - `runMeshServiceStartup(deps)` loads both journals read-only, applies the
    combined decision, and runs post-gate stages only on `PROCEED`.
- Both journals are loaded before the decision. No branch writes, removes,
  clears, or reinterprets corrupt journal data. On `PROCEED`, the database key
  is zeroed in `finally` after node initialization/failure, preserving the
  existing cleanup behavior.

### `android/app/src/main/java/mesh/transport/MeshForegroundService.kt`

- `onCreate()` now calls `runMeshServiceStartup(...)` with:
  - `IdentityRestoreTracker(PrefsIdentityRestoreStorage(this)).currentOrCorrupt()`
  - `loadRestoreProgress(PrefsRestoreProgressStorage(this))`
  - production callbacks for Keystore DB-key initialization, `openNode`,
    `setupGattServer`, `startAdvertising`, `startScanning`,
    `startBackgroundLoops`, `restoreMessages`, `refreshNodes`, logging/
    diagnostics, and `stopSelf()`.
- Replaced the old inline identity-only gate and inline startup sequence.
- Non-`STARTED` outcomes return from `onCreate()` after the gate's logging and
  (for corrupt/failure branches) `stopSelf()` handling. Valid identity recovery
  still returns without calling `stopSelf()` to preserve the bound recovery
  flow.

### `android/app/src/test/java/mesh/ui/lattice/LatticeBackupReliabilityTest.kt`

- Updated the existing cold-startup metadata test to expect `PROCEED` for a
  valid metadata journal.
- Added `StartupSideEffectRecorder` and six new regression tests covering the
  service startup gate (see below).

---

## Startup Decision Table

| Identity restore journal | Metadata restore journal | Decision | Service behavior |
|---|---|---|---|
| `Absent` | `Absent` | `PROCEED` | Initializes DB key, opens node, starts GATT/advertising/scanning/background loops, restores messages, refreshes nodes. |
| `Absent` | `Valid` | `PROCEED` | Normal startup; keeps node available so the UI can retry the incomplete metadata restore. Journal is read-only here. |
| `Absent` | `Corrupt` | `BLOCK_CORRUPT_METADATA` | Logs reason, calls `stopSelf()`, returns before DB key, node open, GATT, advertising, scanning, background loops, message restore, or node refresh. |
| `Valid` (any stage) | `Absent` / `Valid` / `Corrupt` | `AWAIT_IDENTITY_RECOVERY` | Logs interrupted identity stage and returns without `stopSelf()`, preserving the existing identity recovery flow. No DB key, node open, GATT, advertising, scanning, or background loops run in `onCreate`; journals are untouched. |
| `Corrupt` | `Absent` / `Valid` / `Corrupt` | `BLOCK_CORRUPT_IDENTITY` | Logs reason, calls `stopSelf()`, returns. No identity initialization, DB key, node open, GATT, advertising, scanning, or background loops. If metadata is also corrupt, both journals were loaded read-only and remain preserved. |

Precedence is explicit: corrupt identity blocks first; valid identity preserves
the existing identity recovery flow; corrupt metadata blocks when identity is
absent; absent/valid metadata proceeds. If both journals are corrupt, both are
loaded read-only, the identity corrupt outcome wins, startup is blocked, and
neither journal is mutated.

---

## Regression Tests Added

In `LatticeBackupReliabilityTest` (six new tests; `LatticeBackupReliabilityTest`
now has 38 tests):

1. `corruptMetadataJournalBlocksServiceStartupWithoutSideEffectsOrMutation`
   - Repeats startup three times against a corrupt metadata journal with an
     absent identity journal.
   - Asserts `BLOCKED_CORRUPT_METADATA` each time, `stopService()` called, and
     zero calls to database-key initialization, `openNode`, GATT setup,
     advertising, scanning, background loops, message restore, or node refresh.
   - Asserts zero writes/removes and unchanged raw corrupt value for both
     preferences.
2. `bothCorruptJournalsBlockStartupAndPreserveBoth`
   - Corrupt identity (whitespace) and corrupt metadata (wrong type).
   - Repeats startup twice; asserts `BLOCKED_CORRUPT_IDENTITY`, no post-gate
     side effects, zero journal writes/removes, and both raw values preserved.
3. `absentMetadataJournalAllowsNormalStartupWhenIdentityAbsent`
   - Both journals genuinely absent.
   - Asserts `STARTED`, exact callback order
     (`dbKey → openNode → gatt → advertise → scan → loops → restore → refresh`),
     node open called once, DB key zeroed after use, no stop, and no journal
     mutation.
4. `validIdentityJournalKeepsAwaitRecoveryBehavior`
   - Valid identity journal (`WIPING`) with absent metadata, and valid identity
     with corrupt metadata.
   - Asserts `AWAITING_IDENTITY_RECOVERY`, progress passed to callback, no
     `stopService()`, no DB key/node/BLE/loop side effects, no journal
     mutations, and corrupt metadata preserved.
5. `validMetadataJournalAllowsStartupForIncompleteRestoreRetry`
   - Valid metadata journal with absent identity.
   - Asserts `STARTED`, DB key/node/GATT/loops run, no stop, and metadata
     journal unchanged (proving valid incomplete-restore retry remains
     possible).
6. `serviceStartupDecisionCoversAllJournalStatesAndPrecedence`
   - Explicit table assertions for corrupt identity dominance, valid identity
     awaiting even with corrupt metadata, corrupt metadata blocking when
     identity is absent, and proceed for absent/valid metadata with absent
     identity.

The existing test `corruptMetadataJournalOnColdStartupBlocksWithoutClearingJournal`
was updated to assert `restoreProgressStartupDecision(Valid) == PROCEED` and
continues to assert corrupt metadata blocks without clearing.

---

## Fresh Verification Results

Executed after the final code edit:

| Command | Working directory | Result |
|---|---|---|
| `.\gradlew.bat :app:testDebugUnitTest --console=plain` | `D:\Lattice\android` | **BUILD SUCCESSFUL in 25s** |
| `.\gradlew.bat :app:assembleDebug --console=plain` | `D:\Lattice\android` | **BUILD SUCCESSFUL in 31s** |
| `cargo test -p mesh-store -p mesh-ffi` | `D:\Lattice` | **Exit code 0** |

### JVM Unit Test Counts (Parsed From JUnit XML)

| Test class | Tests | Failures | Errors | Skipped |
|---|---:|---:|---:|---:|
| `mesh.ui.lattice.LatticeBackupFormatTest` | 12 | 0 | 0 | 0 |
| `mesh.ui.lattice.LatticeBackupReliabilityTest` | 38 | 0 | 0 | 0 |
| `mesh.ui.lattice.LatticeProfileFreshnessTest` | 5 | 0 | 0 | 0 |
| `mesh.ui.lattice.LatticeProfileSigningTest` | 3 | 0 | 0 | 0 |
| `mesh.ui.lattice.Pbkdf2Test` | 2 | 0 | 0 | 0 |
| `mesh.ui.lattice.RecoveryCodeTest` | 5 | 0 | 0 | 0 |
| **Total** | **65** | **0** | **0** | **0** |

### Rust Test Counts (Parsed From Cargo Output)

| Target | Passed | Failed | Ignored |
|---|---:|---:|---:|
| `mesh-ffi` unit tests | 24 | 0 | 0 |
| `mesh-store` unit tests | 37 | 0 | 0 |
| `mesh-store` doc-tests | 0 | 0 | 0 |
| **Total** | **61** | **0** | **0** |

Cargo emitted three pre-existing unused-variable warnings in
`crates/store/src/backup.rs` and expected SQLCipher `ERROR CORE` lines from
negative wrong-key tests; cargo exited `0`.

Debug APK was assembled at
`android/app/build/outputs/apk/debug/app-debug.apk` (debug build only; no
release build was performed).

---

## Confirmation: Corrupt Metadata Blocks Native Node and BLE Initialization

- In the production `onCreate()` wiring, `runMeshServiceStartup` evaluates the
  combined decision before invoking any startup callback.
- For `BLOCK_CORRUPT_METADATA`, the only executed operations are the two
  read-only journal loads, diagnostics logging, and `stopService()`; the
  function returns `BLOCKED_CORRUPT_METADATA` immediately.
- `initializeDatabaseKey`, `openNode`, `setupGattServer`, `startAdvertising`,
  `startScanning`, `startBackgroundLoops`, `restoreMessages`, and
  `refreshNodes` are not reachable on that branch. Therefore no database-key
  generation occurs, no native node opens, and no GATT server, advertising,
  scanning, or background mesh loops start.
- The startup gate executes after the existing foreground notification, wake
  lock, Bluetooth adapter/permission/enabled checks, listener creation, and
  orphan restore-temp cleanup. Those pre-gate checks do not initialize the DB
  key, native node, GATT server, advertising, scanning, or background loops.
- Corrupt journals are only read (`contains`/raw preference read) and never
  written, cleared, removed, or reinterpreted. Repeated startup attempts in
  the tests leave both corrupt journals byte-for-byte unchanged in their
  preference values and produce zero writes/removes.

---

## Remaining Limitations

- These are JVM unit tests of the pure decision function and injectable startup
  orchestration. They do not execute the Android `Service` lifecycle,
  `SharedPreferences` runtime, Keystore, Bluetooth stack, or Compose UI. No
  Android instrumentation/device/emulator tests were run in this pass, and
  service lifecycle/crash-loop behavior on a physical device is not claimed
  from the JVM tests alone.
- The service still performs its existing foreground notification, wake-lock,
  Bluetooth availability/permission checks, listener setup, and orphan
  restore-temp cleanup before the journal gate. The metadata gate specifically
  prevents DB-key initialization, native node open, GATT/advertising/scanning,
  background loops, message restore, and node refresh.
- Existing explicit identity-recovery methods (`restoreIdentity`,
  `finishInterruptedIdentityRestore`) were intentionally left unchanged to
  preserve the valid identity recovery flow; this pass gates normal
  `MeshForegroundService.onCreate()` startup. When identity recovery is valid
  and metadata is also corrupt, the service preserves the identity recovery
  path and leaves the corrupt metadata journal untouched.
- This review covers only the metadata startup gate; Findings A/B/C behavior
  from prior commits was not reworked in this pass.

---

## Restricted Assets

No restricted assets were accessed or modified:

- Production keystore/signing credentials were not touched.
- No release APK was built, replaced, or published.
- `applicationId` remains `mesh.app`; no v3 signing lineage was introduced.
- F9 group-storage architecture/schema/encryption was not changed.
- Gradle wrapper files were not modified.
- No unrelated working-tree changes were reset, stashed, discarded, or
  overwritten.
- No commit, push, tag, or GitHub release was created.

**Repository changes for this pass:** modified
`android/app/src/main/java/mesh/transport/MeshForegroundService.kt`,
`android/app/src/main/java/mesh/ui/lattice/LatticeRecoveryState.kt`,
`android/app/src/test/java/mesh/ui/lattice/LatticeBackupReliabilityTest.kt`;
new file `METADATA_RECOVERY_GATE_REVIEW.md`.
