# Lattice v2.4.1 — Validation Summary

**Repository:** `D:\Lattice`
**Branch:** `main`
**Baseline HEAD:** `c37def02e7c0e54adc96684004cbf589824ffd60`
**Validation date:** 2026-12-23

This file supersedes the earlier v2.4.1 validation summary. Earlier counts and
device claims are separated from commands actually executed in this session.

---

## Commands Executed (Fresh, After Final Edits)

| Command | Working directory | Result |
|---------|-------------------|--------|
| `.\gradlew.bat :app:testDebugUnitTest --console=plain` | `D:\Lattice\android` | **BUILD SUCCESSFUL** — 59 tests, 0 failures/errors/skipped |
| `.\gradlew.bat :app:assembleDebug --console=plain` | `D:\Lattice\android` | **BUILD SUCCESSFUL** — debug APK assembled |
| `cargo test -p mesh-store -p mesh-ffi` | `D:\Lattice` | **exit 0** — 61 passed, 0 failed/ignored |

### Exact JVM Test Counts (JUnit XML)

| Test class | Tests | Failures | Errors | Skipped |
|------------|------:|---------:|-------:|--------:|
| `mesh.ui.lattice.LatticeBackupFormatTest` | 12 | 0 | 0 | 0 |
| `mesh.ui.lattice.LatticeBackupReliabilityTest` | 32 | 0 | 0 | 0 |
| `mesh.ui.lattice.LatticeProfileFreshnessTest` | 5 | 0 | 0 | 0 |
| `mesh.ui.lattice.LatticeProfileSigningTest` | 3 | 0 | 0 | 0 |
| `mesh.ui.lattice.Pbkdf2Test` | 2 | 0 | 0 | 0 |
| `mesh.ui.lattice.RecoveryCodeTest` | 5 | 0 | 0 | 0 |
| **Total** | **59** | **0** | **0** | **0** |

### Exact Rust Test Counts (Cargo Output)

| Target | Tests | Result |
|--------|------:|--------|
| `mesh-ffi` unit tests | 24 | 24 passed, 0 failed, 0 ignored |
| `mesh-store` unit tests | 37 | 37 passed, 0 failed, 0 ignored |
| `mesh-store` doc-tests | 0 | 0 passed |
| **Total** | **61** | **61 passed** |

Output notes:

- `cargo test` reported three pre-existing unused-variable warnings in
  `crates/store/src/backup.rs` and SQLCipher `ERROR CORE` lines from negative
  wrong-key tests; all tests passed and cargo exited `0`.
- Debug APK artifact produced at
  `android/app/build/outputs/apk/debug/app-debug.apk` by `:app:assembleDebug`.

---

## Release-Blocker Findings Validated This Pass

| Finding | Result | Fresh Evidence |
|---------|--------|----------------|
| **A — Corrupt journals (blocking, no crash loop/bypass)** | **Implemented + JVM-verified at storage/decision level; UI compiles** | 7 new journal tests in `LatticeBackupReliabilityTest`; blocking screens wired in `LatticeApp`, `MigrationScreen`, `RecoveryScreens`; service startup gate updated |
| **B — Atomic replacement (failure injection/API routing)** | **Verified via JVM failure injection + host platform tests** | 5 new atomic tests in `LatticeBackupReliabilityTest`; injectable `AtomicFileWriteOps` and `AtomicReplaceOps` |
| **C — Test counts/reports reconciled** | **Verified + reports rewritten** | Fresh XML/Cargo parsing above; all four root reports consistent |

---

## Finding A Validation Details

- Storage tests cover:
  - genuinely missing key → `Absent`;
  - blank (`""`), whitespace (`"   \t\n"`), malformed JSON (`"{not-json"`),
    unsupported version (`2`), invalid stage, negative timestamp, contained
    null, wrong types (`42`, `true`, list, map) → `Corrupt`;
  - contains/read exceptions (`SecurityException`, `ClassCastException`) →
    `Corrupt`;
  - valid journals round-trip and reload as `Valid`;
  - load/retry performs zero writes and zero removes on corrupt journals;
  - startup decisions map absent → `PROCEED`, valid → `AWAIT_RECOVERY`,
    corrupt → `BLOCK_CORRUPT` for identity and metadata.
- Source behavior verified by inspection/compile:
  - `MeshForegroundService.onCreate` gates before Keystore/dbKey/`openNode`;
    corrupt stops without generating fresh identity or wiping.
  - `LatticeApp` blocks corrupt identity/metadata before onboarding/shell;
    retry only reloads.
  - `MigrationScreen` blocks corrupt restore progress and disables BackHandler
    bypass.
  - `CorruptJournalRecoveryScreen` exposes retry only (no dismiss/bypass).
  - Valid interrupted-restore recovery flow remains.
- Not executed: Android service runtime test and Compose UI interaction test.

---

## Finding B Validation Details

New tests cover:

1. New destination creation and replacement of existing target with complete
   current bytes.
2. Failed replacement (`false` and thrown exception) preserves original bytes
   and cleans temp.
3. Interrupted write preserves existing original, leaves new target absent,
   never calls replacement, cleans temp.
4. Host platform behavior for API 24/25/26 branches on new and existing
   targets; target is never partial or deleted.
5. Deterministic API routing:
   - API 26 calls atomic move only on success;
   - API 24/25 call rename only;
   - `AtomicMoveNotSupportedException` on API 26 falls back to rename;
   - failed rename returns false preserving original (no delete fallback);
   - other API 26 exception fails closed without fallback;
   - end-to-end injected unsupported replacement preserves old bytes and
     removes only same-directory temp.

Guarantees/limits:

- Temp is always written in the target directory (same filesystem), synced
  before replacement, and cleaned in `finally`; original is never deleted to
  force replacement.
- No portable parent-directory fd fsync exists; power-loss durability of the
  rename entry is best-effort (process death covered).
- API 24–25 relies on POSIX `renameTo` semantics; unsupported/failed
  replacement fails closed.
- Real Android API 24–25 and API 26+ device tests were not executed.

---

## Verified vs Prior/Unverified Claims

### Verified this session

- Fresh JVM suite: **59 passed**.
- Fresh Rust suite: **61 passed**.
- Fresh debug assemble successful.
- All 12 new Finding A/B tests compiled and passed in the fresh JVM run.
- Existing tests for F1 snapshot limit, F2/F3 bounded input/zero-read guard,
  F5 temp naming, profile freshness/signing, PBKDF2, and recovery codes passed
  in the fresh JVM/Rust runs as applicable.

### Prior-reported / not independently verified this session

- Older reports listed conflicting JVM counts (27, 39, 47) and Rust counts
  (60/61), and claimed `LatticeApp` crash behavior on corrupt journals; those
  statements were stale/inconsistent and are superseded by this summary.
  Baseline `c37def0` source contains 20 reliability tests (47 total JVM source
  tests); this pass adds 12, giving 59 freshly executed tests.
- Earlier device/emulator and physical BLE validation claims were not re-run.
- `adb devices` returned no devices; no AVD was available; no `androidTest`
  source set or dependencies exist in `android/app/build.gradle`.
- Production-signed build/release APK validation was not performed.
- Power-loss rename durability, real provider `AtomicMoveNotSupported`
  behavior, and Android service/Compose runtime UI were not device-tested.

---

## State Machines (Implemented Behavior)

```
Recovery journal load outcome
  missing key                         -> Absent
  valid current codec                 -> Valid(data)
  blank/whitespace                     -> Corrupt
  malformed JSON                       -> Corrupt
  unsupported version                  -> Corrupt
  invalid stage / negative timestamp   -> Corrupt
  wrong preference type / null value   -> Corrupt
  contains/read exception              -> Corrupt
  (loading never writes/removes/clears)

Startup identity gate (MeshForegroundService.onCreate, before Keystore/dbKey/openNode)
  Absent  -> PROCEED (normal startup)
  Valid   -> AWAIT_RECOVERY (defer node for existing RecoveryScreen)
  Corrupt -> BLOCK_CORRUPT (log, stopSelf, return; no fresh identity/wipe)

UI startup
  corrupt identity journal  -> blocking CorruptJournalRecoveryScreen, return before onboarding/shell
  corrupt metadata journal  -> blocking CorruptJournalRecoveryScreen, return before onboarding/shell
  valid identity recovery   -> existing IdentityRecoveryScreen
  valid metadata restore    -> existing RestoreIncompleteDialog/retry card
  retry                     -> re-read journal only; never set Absent in memory

Atomic replacement
  same-dir UUID temp -> write + flush + fd.sync -> replace:
    API 26+ : Files.move(ATOMIC_MOVE, REPLACE_EXISTING)
              AtomicMoveNotSupported -> same-dir renameTo
              other exception        -> fail closed
    API 24-25: same-dir renameTo
  success -> target has complete bytes; temp cleaned
  failure -> IllegalStateException; original bytes preserved; temp cleaned
```

---

## Scope, Restricted Assets, and Delivery

- Changed this pass: `LatticeRecoveryState.kt`, `MeshForegroundService.kt`,
  `LatticeApp.kt`, `MigrationScreen.kt`, `RecoveryScreens.kt`,
  `LatticeBackupIO.kt`, `LatticeBackupReliabilityTest.kt`, and four root
  Markdown reports.
- Not accessed/modified this pass: production keystore/signing credentials,
  release APK artifacts, Gradle wrapper files, `KeystoreHelper.kt`,
  screenshots. Previous wrapper/KeystoreHelper/screenshot changes belong to
  existing committed history (`2d082bd`) and were not reverted.
- No release build, no v3 signing lineage, no tags or GitHub releases.
- `applicationId` remains `mesh.app`; F9 group storage
  schema/encryption/architecture untouched.
- Delivery: committed on `main` and pushed to `origin/main`.
