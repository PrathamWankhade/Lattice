# Testing and validation

> Reproducible core tests, network simulation, and physical-device verification.

Lattice requires three complementary validation levels: Rust tests for protocol
correctness, deterministic simulation for routing behavior, and physical Android
devices for radio, lifecycle, permission, and user-interface behavior.

## Contents

- [Test strategy](#test-strategy)
- [Rust workspace tests](#rust-workspace-tests)
- [Network simulation](#network-simulation)
- [Recorded baseline](#recorded-baseline)
- [Android build verification](#android-build-verification)
- [Two-phone acceptance test](#two-phone-acceptance-test)
- [Three-phone relay test](#three-phone-relay-test)
- [Debug drivers and logs](#debug-drivers-and-logs)
- [Recording results](#recording-results)

## Test strategy

| Level | What it establishes | What it cannot establish |
| --- | --- | --- |
| Rust unit/integration tests | Codec, crypto, store, router, and deterministic protocol behavior | Android BLE reliability, permissions, battery use, or UI behavior |
| Multi-node simulator | Reproducible delivery, replication, starvation, and contact-budget behavior | Real radio propagation, handset limits, or background restrictions |
| Physical-device tests | End-to-end Android discovery, connection, delivery, identity, and lifecycle | Protocol correctness across every simulated topology |
| Long-duration device runs | Battery, reconnection, storage, and delayed-delivery behavior under a specific device matrix | Universal performance across Android vendors and environments |

A successful simulator run is not a substitute for an on-device test. A successful
single handset test is not evidence of multi-hop delivery.

## Rust workspace tests

Run from the repository root:

```powershell
# Default workspace tests; no SQLCipher/OpenSSL build required.
cargo test --workspace

# Style and lint checks.
cargo fmt --all -- --check
cargo clippy --workspace --all-targets -- -D warnings
```

### SQLCipher persistence tests

```powershell
cargo test -p mesh-store --features sqlcipher
```

This feature builds vendored OpenSSL and can take approximately ten minutes on its
first run. The build uses `no-asm`, so NASM is not required.

On Windows, use a native Perl rather than Git's Cygwin Perl. One known working
option is Strawberry Perl:

```powershell
winget install -e --id StrawberryPerl.StrawberryPerl
$env:Path = "C:\Strawberry\perl\bin;C:\Strawberry\c\bin;$env:Path"
```

The native Perl is required because the Cygwin environment can lack
`Locale::Maketext::Simple`, which the OpenSSL build expects.

## Network simulation

The simulator uses the real codec, envelope, router, and store. Only radio behavior
and the contact schedule are synthetic. A fixed seed makes packet IDs, contacts,
mobility, and traffic reproducible.

### Common scenarios

```powershell
# Recorded-baseline shape: 50 nodes, 600 rounds, deterministic seed.
cargo run -p mesh-sim -- --nodes 50 --rounds 600 --seed 42

# Multi-hop chain with more frequent message generation.
cargo run -p mesh-sim -- --scenario chain --nodes 6 --rounds 400 --msg-rate 0.3

# Node churn in a larger random network.
cargo run -p mesh-sim -- --offline-rate 0.02 --nodes 40 --rounds 800

# Increase the per-contact frame budget for comparison.
cargo run -p mesh-sim -- --nodes 50 --rounds 600 --seed 42 --max-frames 256
```

### Options

| Option | Default | Meaning |
| --- | ---: | --- |
| `--nodes <n>` | 50 | Number of virtual nodes |
| `--rounds <n>` | 600 | Number of simulation rounds |
| `--seed <n>` | 42 | Deterministic random seed |
| `--scenario <name>` | `random` | `random` or `chain` topology |
| `--radius <m>` | 150 | Contact radius in metres |
| `--area <m>` | 1000 | Side of the square simulation area |
| `--msg-rate <f>` | 0.03 | Per-node message probability per round |
| `--ttl <n>` | 7 | Bundle hop budget |
| `--max-frames <n>` | 64 | Frames allowed per contact |
| `--round-secs <n>` | 30 | Simulated seconds per round |
| `--offline-rate <f>` | 0 | Per-node churn probability per round |

Use `cargo run -p mesh-sim -- --help` for the built-in summary.

## Recorded baseline

Baseline configuration: **50 nodes, 600 rounds, 30 seconds per round, 150 m contact
radius, and 64 frames per contact**.

```powershell
cargo run -p mesh-sim -- `
  --nodes 50 --rounds 600 --seed 42 `
  --radius 150 --round-secs 30 --max-frames 64
```

| Metric | Recorded value |
| --- | ---: |
| Delivery ratio | **96.4%** (809 / 839) |
| Latency p50 / p95 / max | 150 s / 1,200 s / 2,880 s |
| Duplicate frames | 0 |
| Traffic per node per day | 2.6 MB |
| Average relay queue | 1,564 bundles / 530 KiB |
| Average Bloom layers | 8.6 (~2.2 KB summary) |

These are historical engineering results for the stated configuration, not a live
CI badge or a guarantee for another revision or topology.

### What the baseline revealed

1. **Contact budgets exposed starvation.** With a naive oldest-first candidate
   window, delivery was only 34%. Once a node held more than 512 bundles, newly
   generated messages could be excluded from the candidate window. Reserving 25%
   of each contact budget for fresh traffic raised delivery to 96.4% at the same
   64-frame cap. A 256-frame cap reached 96.5%, but used approximately four times
   the airtime.
2. **Epidemic replication is expensive.** Most nodes stored most messages—about
   1,500 bundles or 530 KiB on average. Destination-aware forwarding is the primary
   planned optimization for reducing this replication cost.
3. **Summary size matters.** A 2.2 KiB Bloom summary requires roughly sixteen BLE
   frames at a 142-byte payload budget. Larger meshes need summary caps, controlled
   retransmission, or a more efficient bulk-reconciliation mechanism.

## Android build verification

After building the Rust JNI libraries as described in the
[Android guide](../android/HOW_TO_RUN.md), run:

```powershell
Set-Location android
.\gradlew.bat :app:assembleDebug
```

Expected result:

```text
BUILD SUCCESSFUL
```

The APK should exist at:

```text
android/app/build/outputs/apk/debug/app-debug.apk
```

Install it on an attached, authorized device:

```powershell
adb devices
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

For a clean native-linkage check, confirm that the installed APK contains the ABI
appropriate for the device. Most current physical phones use `arm64-v8a`; some older
devices require `armeabi-v7a`.

## Two-phone acceptance test

Use two physical phones, A and B, with Lattice installed. Emulator Bluetooth is not
a substitute for this test.

### Preparation

1. Install the same debug revision on both phones.
2. Grant **Nearby devices** on Android 12 and later. On Android 11 and earlier,
   grant Location and enable system Location services if required for BLE scanning.
3. Grant Camera for QR verification and Notifications for foreground-service
   visibility.
4. For a genuinely offline test, enable Airplane mode and then manually re-enable
   Bluetooth on both devices.
5. Keep both apps open and unlocked during initial discovery.

### Discovery and connection

- [ ] Chats opens without a service-error banner.
- [ ] Network initially reports scanning or nearby devices.
- [ ] Within approximately 30 seconds, each phone displays the other under People
      and as a node in Network.
- [ ] A connected peer has both a color/icon state and readable connection text.
- [ ] Selecting the peer in Network opens its inspector; **Message** opens the
      correct conversation.

### Identity verification

- [ ] On phone A, open **Settings → Identity & keys** and display the identity QR.
- [ ] On phone B, after the peer has been discovered, use the QR action in People or
      **Settings → Verify with QR** to scan phone A.
- [ ] Confirm that the displayed peer and safety number match expectations.
- [ ] Choose **Mark verified** and confirm that the contact displays a verified
      indicator.
- [ ] Force-stop and reopen Lattice; the identity and verification state persist.

An identity QR cannot verify a peer that has never been seen over BLE. Complete
discovery first.

### Direct messaging and receipts

- [ ] Send a text message from A to B.
- [ ] B displays the message in the correct conversation.
- [ ] A shows **Sent · awaiting receipt** before the acknowledgement and
      **Delivered** after it arrives.
- [ ] Delivery can take until the next synchronization cycle; do not treat an
      immediate pending state as a failure.
- [ ] The conversation remains readable with Message details collapsed; opening it
      reveals packet/custody diagnostics.

## Three-phone relay test

Use phones A, B, and C. Position them so A can reach B and B can reach C, while A
and C cannot reliably discover each other directly.

1. Establish the A–B and B–C links and confirm them in Network.
2. From A, send a direct message to C's verified or discovered identity.
3. Confirm that A does not report immediate delivery without an acknowledgement.
4. On B, inspect **Settings → Custody queue** and verify that the bundle is held for
   forwarding where the routing state requires it.
5. Bring C into contact with B if it is not currently connected.
6. Confirm that C receives the sealed message without any internet connection.
7. Wait for the acknowledgement to travel back to A; only then should A show
   **Delivered**.
8. Repeat with a device restart to check bundle and identity persistence.

If A and C are close enough to form a direct link, the test does not prove relay
behavior. Increase separation or control the contact sequence and repeat.

## Debug drivers and logs

### Launch the main activity

```powershell
adb shell am start -n mesh.app/mesh.ui.MeshDiagnosticActivity
```

### Send a debug message through ADB

Debug builds accept an optional one-shot message intent:

```powershell
# Use the first eligible connected peer.
adb shell am start -n mesh.app/mesh.ui.MeshDiagnosticActivity `
  --es send_body "hello from ADB"

# Target a specific Ed25519 identity (full hexadecimal key).
adb shell am start -n mesh.app/mesh.ui.MeshDiagnosticActivity `
  --es send_to "<ed25519-hex>" --es send_body "hello from ADB"
```

The driver waits up to 30 seconds for an eligible peer with both Ed25519 and X25519
identity material. It is intended for development builds only.

### Capture focused logs

```powershell
adb logcat -s OneBitMeshBLE:V MeshNodeWrapper:V AndroidRuntime:E
```

Useful events include:

```text
BLE Advertising started
BLE Scanner started
[Central] Negotiated MTU=...
[Central] Link ready ...
[Peripheral] Central subscribed to TX notifications
Delivery receipt for ...
Delivered message from ...
WakeLock acquired
BLE liveness: ... restarting
```

Raw Bluetooth addresses and identity prefixes in development logs are diagnostic
data. Do not publish logs from a sensitive test without reviewing them first.

## Recording results

For reproducible device reports, capture the following with every run:

| Field | Example |
| --- | --- |
| Commit | Full Git commit hash |
| Device matrix | Model, Android version, vendor build, ABI |
| App configuration | Debug/release, routing strategy, power mode |
| Environment | Distance, obstacles, interference, airplane-mode state |
| Scenario | Direct, relay, reconnect, restart, expiry, or long-duration soak |
| Message workload | Count, payload sizes, send times, recipients |
| Outcome | Discovered, connected, received, acknowledged, failed, or expired |
| Timing | Discovery, delivery, acknowledgement, and reconnect latency |
| Resources | Battery change, relay storage, and relevant log excerpts |
| Evidence | Commit-linked logs and, where useful, screenshots or a screen recording |

A useful defect report includes the exact commit and reproduction sequence, not
only a screenshot of the final state.

---

**Related:** [Android setup](../android/HOW_TO_RUN.md) ·
[System architecture](ARCHITECTURE.md) · [Security model](SECURITY.md)
