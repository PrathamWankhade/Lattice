# Testing and validation

> Reproducible core tests, network simulation, and physical-device verification.

Lattice uses three complementary validation levels: Rust tests for protocol
correctness, deterministic simulation for routing behavior, and physical Android
devices for radio, lifecycle, permission, and user-interface behavior. Emulator
runs can supplement these with UI, identity-recovery, and updater checks, but
they do not exercise real BLE radio or vendor background management.

## Contents

- [Test strategy](#test-strategy)
- [Rust workspace tests](#rust-workspace-tests)
- [Network simulation](#network-simulation)
- [Recorded baseline](#recorded-baseline)
- [Android build verification](#android-build-verification)
- [Emulator validation for v2.4.1 hardening](#emulator-validation-for-v241-hardening)
- [Emulator validation for 2.4.0](#emulator-validation-for-240)
- [Emulator validation for 2.3.0](#emulator-validation-for-230)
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
| Emulator checks | UI flows, identity backup/restore, group/profile routing, and updater happy/rejection paths against a local test server | Real BLE range, radio reliability, vendor power management, or multi-hop delivery |
| Long-duration device runs | Battery, reconnection, storage, and delayed-delivery behavior under a specific device matrix | Universal performance across Android vendors and environments |

A successful simulator run is not a substitute for an on-device test. A successful
single handset test is not evidence of multi-hop delivery.

## Rust workspace tests

Run from the repository root:

```powershell
# Workspace tests use bundled SQLCipher + LibTomCrypt (no OpenSSL).
cargo test --workspace

# Formatting check.
cargo fmt --all -- --check
```

The FFI crate includes a protocol-level fragmentation round trip,
`large_direct_message_is_fragmented_and_reassembled_on_receipt`, which seals a
payload larger than one BLE frame with an explicit `max_payload` budget, checks
that it leaves as multiple `IS_FRAGMENT` frames, feeds them back through
`on_bytes_received`, and confirms the recipient decrypts the original body. The
v2.4.1 source's `mesh-ffi` suite has 21 tests (18 in published
v2.4.0), covering fragmentation, custody, sync, provisioning frames, identity
seed restore (`open_with_seeds_restores_identity_and_persists_it`), first-run
seed export, fail-closed open when protected seeds are missing, the rotating
BLE advertising token, signed-profile verification/tamper rejection, and scans
never creating placeholder peers.

The security regression suites in the v2.4.1 source are:

- `mesh-store` (30 tests; 25 in published v2.4.0):
  `legacy_plaintext_data_and_seeds_are_encrypted_and_cleared_after_migration`
  and `encrypted_database_hides_plaintext_in_db_and_wal` verify ciphertext at
  rest, plaintext/WAL/key failure, and legacy migration cleanup;
  `atomic_delivery_rolls_back_as_a_unit_on_late_storage_failure`,
  `receipt_confirmation_rolls_back_and_commits_atomically`, and
  `local_send_commit_survives_reopen_and_duplicate_gate_rolls_back` cover
  single-transaction delivery/receipt/local-send accounting; and
  `placeholder_peer_rows_are_purged` covers stale scan-placeholder cleanup.
- `mesh-dtn` (28 tests):
  `dropped_unauthenticated_packets_are_not_advertised_as_seen`,
  `malformed_and_expired_frames_do_not_poison_destination_dedup`,
  `relay_seen_cache_is_bounded_temporary_and_not_persisted`, and
  `expired_and_malformed_frames_do_not_suppress_relay_forwarding` cover
  packet-ID poisoning and bounded relay dedup.
- `mesh-protocol` (31 tests; 27 in published v2.4.0):
  `rejects_fragment_from_a_different_peer_without_touching_pending`,
  `enforces_per_peer_and_global_message_quotas`,
  `enforces_aggregate_metadata_cap`, and `prune_reclaims_all_accounting` cover
  bounded reassembly and link-peer origin binding.
- `mesh-ffi` (21 tests; 18 in published v2.4.0):
  `existing_identity_without_protected_seeds_fails_closed` and
  `first_run_exports_seeds_that_reopen_the_same_identity` cover identity storage
  lifecycle at the FFI boundary; `advertising_token_rotates_and_hides_routing_hint`,
  `profile_signatures_verify_and_reject_tampering`, and
  `scanning_never_creates_placeholder_peers` cover v2.4.1 hardening. All 50
  exported `extern "C"` bodies were inspected for `ffi_guard` panic boundaries
  and poisoned-lock fail-closed behavior; no sanitizer or fuzzing run was done.

Total workspace Rust tests in the v2.4.1 source: 145 (`mesh-crypto`
33, `mesh-dtn` 28, `mesh-ffi` 21, `mesh-protocol` 31, `mesh-sim` 2,
`mesh-store` 30), all passing via
`cargo test --workspace -- --test-threads=4`. The historical v2.4.0 counts were
133 (`mesh-ffi` 18, `mesh-protocol` 27, `mesh-store` 25).

`cargo clippy --workspace --all-targets -- -D warnings` is not a clean gate on
this revision: the workspace has pre-existing baseline lints (for example
`type_complexity`, derivable impls, and FFI `not_unsafe_ptr_arg_deref`). Keep
Clippy cleanup separate from release verification and do not report a clean
`-D warnings` run unless the baseline has been fixed.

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

The source declares version **2.4.1** (`versionCode = 9`); the latest published
release remains v2.4.0 (`versionCode = 8`, `versionName = "2.4.0"`), and no
v2.4.1 release has been published. Version 2.4.0 replaces the bundled SQLite
backend with bundled SQLCipher + LibTomCrypt through
the vendored `libsqlite3-sys` patch and changes the native lifecycle, so rebuild
the JNI libraries for all three Android ABIs (step 3 uses
`cargo ndk --platform 24 ...`) before assembling the APK so the packaged
`libonebit_ffi.so` matches the Kotlin interface. The v2.4.1 source also adds
profile sign/verify FFI exports and must likewise be rebuilt for all three ABIs.
Earlier notes: v2.3.0 added `onebit_mesh_node_open_with_seeds` (identity
restore), v2.1.0 changed the native receipt path, and v2.2.x was pure Kotlin.

Android JVM tests in the v2.4.1 source run with
`:app:testDebugUnitTest` (13 passing: `RecoveryCodeTest` 5,
`LatticeProfileFreshnessTest` 5, `LatticeProfileSigningTest` 3).

### Release signing configuration (v2.4.1 source gate)

`android/app/build.gradle` intentionally has no release debug-signing fallback.
Release signing material must be supplied externally through Gradle properties
`lattice.release.storeFile`, `lattice.release.storePassword`,
`lattice.release.keyAlias`, `lattice.release.keyPassword`, or the environment
variables `LATTICE_RELEASE_STORE_FILE`, `LATTICE_RELEASE_STORE_PASSWORD`,
`LATTICE_RELEASE_KEY_ALIAS`, `LATTICE_RELEASE_KEY_PASSWORD`. A `taskGraph.whenReady`
gate fails any `:app` release task graph before work if any value is missing or
`project.file(releaseStoreFile)` is not an existing file. The published v2.4.0
APK remains debug-signed and debuggable; no external release keystore exists in
the repository, and no release build, certificate rotation, or publishing has
been performed.

For release tests, `android/app/build.gradle` accepts quoted Gradle overrides:
`"-Plattice.versionCode=7"`, `"-Plattice.versionName=2.3.0"`, and
`"-Plattice.updateManifestUrl=http://10.0.2.2:8765/update.json"`. These are for
test fixture builds only; the release defaults remain `9` / `2.4.1` and the
GitHub release manifest URL.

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
- [ ] A shows **Sent · awaiting receipt** only until the acknowledgement and
      changes to **Delivered** on the same connected link, normally within one
      BLE round-trip rather than the old 30-second sync window.
- [ ] If the immediate receipt write fails, the bundle remains queued and can
      still be offered during a later synchronization cycle.
- [ ] The conversation remains readable with Message details collapsed; opening it
      reveals packet/custody diagnostics.

### Onboarding, profile, and rich chat (v2.0.0)

- [ ] On a fresh install (or after clearing app data), the three onboarding pages
      appear; page 3 requires a name, accepts an avatar from camera or gallery,
      shows the generated `LT-XXXX-XXXX-XXXX` ID, and persists the profile.
- [ ] Text entered in the name, about, search, and composer fields is legible in
      both Dark and Light appearances.
- [ ] Tapping a conversation header opens Contact info (avatar, name, Lattice ID,
      safety number, message/media counts) and Back returns to the conversation.
- [ ] Tapping the header of a group conversation opens Group info with group ID,
      message/media counts, and members.
- [ ] The attach toggle opens Camera, Photos, Location, and Live location; Emoji
      and GIF open their respective panels.
- [ ] Emoji-only messages render enlarged; mixed prose stays at body size.
- [ ] A GIF sticker sends and renders as an animated sticker on the other phone.
- [ ] A gallery or camera photo arrives on the other phone as a rendered image and
      both sender and receiver show **Delivered** for the message.
- [ ] Current location sends a coordinate card whose Open in Maps action works.
- [ ] Live location shows a 15-minute countdown, updates every ~20 seconds while
      the conversation is open, and ends cleanly.
- [ ] Long-press reaction adds/removes an emoji pill; the reaction also appears on
      the peer's copy of that message.
- [ ] Settings → Appearance switches System/Light/Dark; every surface, including
      inputs and the About icon tile, follows the palette and the launcher alias
      updates.
- [ ] With no nearby devices, Network shows only the calm empty state with no
      stray radar geometry; with peers present, the topology and inspector return.
- [ ] Remove animations in Android accessibility settings stops decorative radar
      and GIF animation without hiding message content or state.

### Conversation management and delivery polish (v2.1.0)

- [ ] Long-press a direct chat or group card and confirm the sheet offers info,
      pin/unpin, clear history and delete.
- [ ] Pin a chat/group: it receives a pin mark and sorts above unpinned rows.
- [ ] Clear history hides old messages but keeps the conversation; delete hides
      it until newer activity arrives.
- [ ] Send a message, reaction, edit or delete and confirm the conversation moves
      to the top of its section using the newest activity.
- [ ] Long-press an outgoing text bubble: Copy works, Edit prefills the composer
      and the peer sees the edited text, Delete removes it on both devices.
- [ ] Long-press an incoming bubble offers Copy and Delete for me; the local
      tombstone survives restart.
- [ ] Tap a shared photo: the full-screen viewer opens, pinch/double-tap zoom and
      tap-to-close work.
- [ ] With the conversation closed, an incoming message posts a high-priority
      notification with the sender, preview and theme-matched mark; tapping it
      opens that thread. Reactions/edits/deletes/profile/live updates stay quiet.
- [ ] Change the profile name and about, save, and confirm the peer's contact
      info and chat title update without a new QR scan.
- [ ] Settings → Back up data writes a JSON file; Restore backup replaces local
      profile, media, groups, reactions, pins and message history.
- [ ] Confirm Android auto-backup is disabled and uninstall removes local data.

### Group chat, shared avatars, and refresh (v2.2.0)

- [ ] Create a group on phone A with phone B as a member and send a message.
- [ ] On phone B the group appears automatically (Groups tab and Chats) with the
      same name and member list, and the message is inside the group thread —
      not as a private chat from A.
- [ ] The group message does not appear in the personal conversation between the
      two devices on either side.
- [ ] Member counts agree on both devices (no double-count of "yourself").
- [ ] Incoming group messages show the sender's profile name.
- [ ] A direct notification for a group message shows the group name and opens
      that group's thread when tapped.
- [ ] Save a profile with a photo on phone A; phone B's contact info and chat
      header show A's photo (not just initials).
- [ ] The Chats header refresh button and the Network scan button show a spinner
      while refreshing.
- [ ] Create a group on phone A and do not send a message: phone B shows the
      new group in its Groups tab without a personal-chat entry or notification.
- [ ] Creating a group while a member is out of range delivers the group on
      reconnect (store-and-forward).

### Recorded 2.0.0 results

Device runs used two physical phones on airplane-mode-style offline tests with
Bluetooth enabled:

| Device | Android | Role in run |
| --- | --- | --- |
| Redmi Note 8 (`13785e23`) | 11 / API 30 | Onboarded as Pratham; sent texts, emoji, GIF, location, live location, photos, reactions |
| Redmi 9A (`PR6DMRCEG6NBUGWC`) | 10 / API 29 | Onboarded as Tiku; received, replied, reacted, received photos |

Observed on both phones: onboarding and profile persistence; text contrast fix on
Profile; jumbo emoji send; animated rocket GIF; current location (20.90659,
77.77963); live location with countdown and periodic updates; cross-device
reactions (🔥 and ❤️); contact info and group info pages; and two photo messages
delivered (including one that had previously stalled, delivered after the
store-and-forward fragmentation fix). Phone 2's message database held 73 messages
matching Phone 1, including both photos.

After adb reconnected, the same build was re-checked in a second session: the
Network empty state was captured in the debug-only demo build (`lattice_demo_empty`)
with the clean centered copy and no stray radar geometry; Phone 2 reopened the
conversation and rendered both received photo thumbnails; Phone 1's attachment
panel showed Camera, Gallery, GIF, Location, and Live, and Camera opened the
system camera activity. Both phones were then left in the normal build with
Bluetooth on and an active direct link.

### Recorded 2.1.0 results

The v2.1.0 debug build was installed on Redmi Note 8 (`13785e23`, API 30) and
Redmi 9A (`PR6DMRCEG6NBUGWC`, API 29). On the Note 8: long-press chat actions
and pin mark worked; message long-press showed reactions/Copy/Edit/Delete;
Edit prefilled the composer; Delete-for-me removed an incoming bubble; a photo
opened the full-screen viewer and closed on tap; a reaction updated the inbox
preview to “Reacted ❤️ to a message”; a JSON backup was written and restored;
and a peer deep link opened the correct thread. Rust FFI tests passed (15/15 at
the time; the suite now has 16 tests, including identity seed restore),
including the updated immediate-receipt round trip.

On the Redmi 9A, the same build received the immediate delivery tick for a
direct message and posted a `lattice_messages_v1` notification with the
theme-matched light mark and message body. After a profile save on the Note 8,
the sealed `LATTICE2:{"t":"profile"...}` envelopes for both “test” and the
restored “Pratham” name were present in the Redmi message database, confirming
cross-device profile propagation. The Redmi 9A's `uiautomator` dump returned a
null root during this session, so its contact sheet was verified through the
persisted peer database and notification dump rather than a UI screenshot.

### Recorded 2.2.0 results

The v2.2.0 debug build was installed on Redmi Note 8 (`13785e23`, API 30) and
Redmi 9A (`PR6DMRCEG6NBUGWC`, API 29). A group message sent from the Note 8 to
the pre-existing "tiku" group was verified end to end: the Redmi 9A's group
store gained the `tiku` group automatically with both member keys, and the
message `group-route-test` was stored inside that group with `isOutgoing:false`,
the unwrapped inner body (not the envelope), `senderName:"Pratham"`, and
`confirmed:true`. The Note 8 flipped the same message to **Delivered** and the
group card to **All members received**, confirming the delivery-confirmation
match against the fanned-out envelopes. The Chats header showed the new
**Refresh conversations** button. The Redmi 9A's `uiautomator` dump again
returned a null root, so its side was verified from the persisted group store.
Shared profile photos and the avatar round trip were implemented and compile
clean; live confirmation is pending because the Note 8 disconnected from USB
during the test session.

### Recorded 2.2.1 results

The v2.2.1 debug build was installed on both phones (`versionName=2.2.1`). The
v2.2.0 avatar round trip was completed first once the phones relinked: after
the Note 8 saved its profile, the Redmi 9A downloaded the 9.5 KB profile
envelope (queued while no link was up), logged `Delivered message ... "t":
"profile"` and `Stored peer avatar for 8d5f7741…`, and wrote a valid 256×256
JPEG (8,228 bytes) to `files/peer_avatars/8d5f7741…jpg`; the Note 8 logged the
matching `Delivery confirmed` receipt.

For group creation, a new group **mesh create** was created on the Note 8 with
the Redmi 9A selected and **no message sent**. The Note 8 opened the empty
group thread (“Start the conversation”, “Group chat · 2 members”) and its
database recorded the outgoing `LATTICE2:{"t":"groupcreate","gid":
"group-f5603103-…","gname":"mesh create","members":[…both keys…]}` envelope as
delivered (`status=1`), with the Redmi 9A's `Delivery receipt` logged 17:21:37.
The Redmi 9A disconnected from USB immediately after, so its persisted group
store was not re-read for the auto-created group in this run; the shared
`ensureGroupFromEnvelope` path is the same one verified in the Redmi's group
store for group-chat envelopes in 2.2.0. The `uiautomator` dump on the Redmi 9A
again returned a null root when attempted.

<p align="center">
  <img src="screenshots/create-group.png" alt="Create group bottom sheet on the Note 8 running Lattice 2.2.1" width="250">
  &nbsp;
  <img src="screenshots/profile.png" alt="Profile editor on the Note 8 with the saved avatar photo" width="250">
  &nbsp;
  <img src="screenshots/avatar-received-redmi.jpg" alt="256 by 256 avatar JPEG received and stored on the Redmi 9A" width="125">
</p>
<p align="center"><sub>Original device captures: the group-creation sheet on the Note 8 (v2.2.1), the saved profile with its avatar, and the 256×256 avatar JPEG stored by the Redmi 9A after the sealed profile envelope arrived. More captures are in <a href="screenshots">docs/screenshots</a>.</sub></p>

## Emulator validation for v2.4.1 hardening

The v2.4.1 code-hardening work is in source: the source declares `versionCode 9` /
`versionName 2.4.1`. The emulator pass below ran on the hardening build before
the version-only bump from 2.4.0 / `versionCode 8` to 2.4.1 / `versionCode 9`;
the Gradle build and JVM tests were re-run after the bump. No v2.4.1 release has
been published, and the latest published release remains v2.4.0. Validation
used the `Pixel_4` x86_64 emulator (`emulator-5554`, API 37) only. The two
physical Redmi phones were not installed on or touched; real BLE radio,
duplicate-link behavior across epochs, vendor background policy, battery
behavior, and multi-device relay tests were not re-run.

Workspace checks before the emulator pass:

- `cargo fmt --all -- --check` passed.
- `cargo test --workspace -- --test-threads=4` passed: `mesh-crypto` 33,
  `mesh-dtn` 28, `mesh-ffi` 21, `mesh-protocol` 31, `mesh-sim` 2,
  `mesh-store` 30.
- Android `:app:testDebugUnitTest` passed 13 tests: `RecoveryCodeTest` 5,
  `LatticeProfileFreshnessTest` 5, `LatticeProfileSigningTest` 3.
- `:app:compileDebugKotlin` and `:app:assembleDebug` succeeded with rebuilt JNI
  libraries for `arm64-v8a` (3,391,952 bytes), `armeabi-v7a` (3,086,896 bytes),
  and `x86_64` (3,399,320 bytes); exported symbols were inspected with
  `llvm-nm`.
- Release-signing gate checks: a release task graph with no configuration
  failed with an explicit missing-configuration message; a configured but
  nonexistent keystore failed with
  `Configured release keystore file does not exist`; temporary test keystores
  supplied through Gradle properties and through `LATTICE_RELEASE_*`
  environment variables passed `:app:validateSigningRelease`. Both temporary
  keystores were deleted afterward; no real/production keystore, release build,
  certificate rotation, or publishing was performed.

| Area | Observed result |
| --- | --- |
| Signed profile revisions | Saving a profile on the emulator wrote `profile_revision=1` in `lattice_profile.xml` and logged `Broadcasting signed profile rev=1 to 0 stored peers` |
| Passphrase-encrypted recovery v2 | **Backup keys** produced a `lattice-key:v2:...` code; restoring it with its passphrase restored fingerprint `A0BC3206C5E1E1986C364CB6268DB7D6A6B4B73F6ABCC003487852B8F84530A3`. A wrong passphrase was rejected without changing preferences or data |
| Identity-change wipe | Injected stale preference sidecars and files were removed while `lattice_profile/onboarded_v2` was preserved. Resetting identity generated a fresh fingerprint with no wipe-failure, `FATAL`, or `UnsatisfiedLinkError` logs; restoring the saved v2 code afterward succeeded |
| Legacy recovery import | A synthetic `lattice-key:v1:` code restored its identity and went through the same identity-change wipe path |
| In-place upgrade from published v2.4.0 | `adb install -r` of the hardening debug APK (before the version-only 2.4.1 bump) over the published v2.4.0 install (`Legacy240User`) preserved the profile name, identity fingerprint `2EE9652273A1669644E24C600BD613C6B39B746E843B2B0EB07439B0D48B656E`, and `Operation Alpha` group data. Saving the profile afterward wrote `profile_revision=1` and logged the signed broadcast |
| API 37 emulator quirks | The emulator displayed its Android App Compatibility / 16 KB page-size dialog during install or launch and flows completed after dismissal; hardware StrongBox was not exercised (this emulator environment falls back to the standard Keystore key) |

Not validated in this pass: physical BLE/background behavior, vendor power
management, hardware StrongBox, sanitizer/fuzz testing, an independent
cryptographic/protocol/FFI/Android security review, or production release
signing with a real external keystore and certificate migration plan. Emulator
validation does not establish real BLE radio or background reliability. Source
declares version 2.4.1 / `versionCode 9`; no v2.4.1 release has been published,
and published v2.4.0 assets remain untouched and debug-signed.

## Emulator validation for 2.4.0

The final v2.4.0 debug APK (`versionCode 8`, `versionName 2.4.0`, 36,092,601
bytes, SHA-256
`943a2418d363ffd286a3ffb1fb8c346e455da4f2d3025cd6d73b7fbaa3193602`) was
validated on the `Pixel_4` x86_64 emulator (`emulator-5554`, API 37). The
physical Redmi phones were not installed on or touched during this run; real
BLE radio, vendor background behavior, and multi-device tests were not
re-executed and remain covered only by the earlier recorded runs below.

Workspace checks before the emulator pass:

- `cargo fmt --all -- --check` passed.
- `cargo test --workspace` passed: `mesh-crypto` 33, `mesh-dtn` 28, `mesh-ffi`
  18, `mesh-protocol` 27, `mesh-store` 25, plus 2 simulator tests. The wrong-key
  SQLCipher tests print expected `hmac check failed` diagnostics on stderr.
- `:app:compileDebugKotlin` and `:app:assembleDebug` succeeded. The APK packages
  SQLCipher-linked `libonebit_ffi.so` for `arm64-v8a` (3,365,744 bytes),
  `armeabi-v7a` (3,063,088 bytes), and `x86_64` (3,368,608 bytes).
- Signing-certificate SHA-256 of the v2.4.0 debug APK:
  `0f4705b28754bce34fca8fb0288221eead871cbff9348cb35279b10eadd2064b`.

| Area | Observed result |
| --- | --- |
| Legacy upgrade and migration | Installed over v2.3.0 with a plaintext probe database (122,880 bytes, DELETE journal) containing legacy `local_identity` seeds `0x11`×32 / `0x22`×32 (Ed25519 public key `d04ab232…8737`), peer `MigrationProbe`, and message body `migration probe message 7f3a`. First v2.4.0 launch logged `StrongBox unavailable; using standard Keystore key`, `Generated new database encryption key`, and `Restored 1 messages from the local store`; the UI showed the probe peer/message and Settings → Identity & keys displayed the same `D04AB232742BB4AB3A1368BD4615E4E6D0224AB71A016BAF8520A332C9778737` fingerprint. No `-journal` remained |
| At-rest secrecy | Pulled `mesh_relay.db` (122,880 B), `-wal` (4,152 B), `-shm` (32,768 B), and `mesh_keystore.xml` (451 B) while running. None of the database/WAL/SHM files contained `SQLite format 3`, the raw `0x11`×32/`0x22`×32 seeds, `MigrationProbe`, or `migration probe message 7f3a`. Keystore prefs held `identity_ed_wrapped`, `identity_x_wrapped`, and `db_key_wrapped`, each 60 decoded bytes (12-byte GCM IV + 32-byte ciphertext + 16-byte tag), with no raw or base64 seed. Python `sqlite3` unkeyed open failed with `file is not a database` |
| Force-stop/relaunch | After `am force-stop` and relaunch, logs showed `Restored 1 messages from the local store`, the probe peer/message reappeared, and the identity fingerprint remained `D04AB232…` (exercising Keystore unwrap of the database key and identity seeds) |
| Fail-closed missing seeds | With the service stopped, removed `identity_ed_wrapped`/`identity_x_wrapped` from `mesh_keystore.xml` while keeping `db_key_wrapped`. Launch logged `Failed to initialize native MeshNode` / `IllegalStateException: Failed to create MeshNode`; the UI showed no messages, peers, or group membership (`1 member`, `No messages yet`), and `mesh_relay.db` stayed 122,880 bytes/encrypted. Restoring the original prefs and relaunching recovered the data |
| Wrong/corrupt database key | Replaced `db_key_wrapped` with an invalid 60-byte blob while keeping identity seeds. Launch logged Keystore `VERIFICATION_FAILED` (GCM tag), then `Generated new database encryption key` and `Failed to initialize native MeshNode`; no data appeared and database/WAL sizes and timestamps were unchanged. Because the app stores a fresh wrapped key when unwrap fails, the original prefs and database were restored from test backups before relaunching, which reopened the data |
| Fresh install | Uninstalled and reinstalled the final v2.4.0 APK. First launch logged `StrongBox unavailable; using standard Keystore key`, `Generated new database encryption key`, and GATT/BLE initialization; prefs held three 60-byte wrapped blobs, and `mesh_relay.db` (4,096 B) plus `-wal` (247,232 B) contained no SQLite header/table markers and failed unkeyed SQLite open. Force-stop/relaunch reinitialized the service without `Failed to initialize native MeshNode` (the API 37 emulator showed its system App Compatibility dialog for targetSdk 35 before onboarding) |
| Log audit | Android `Log.*` and Rust output were audited and emulator logs scanned during migration/startup; remaining lines contain IDs, sender keys, lengths, counts, and lifecycle messages. No message body or identity seed appeared in logs |
| Updater | The rejection suite was not re-run for this APK. Same-key `adb install -r` upgrade with a populated legacy database is recorded above. The production in-app update path from a freshly installed, un-onboarded final v2.3.0 APK was exercised against the public GitHub manifest: logs showed `Update available: 2.4.0 (8)`, `Verified update package: 2.4.0 (8)`, and `Opening system installer for 2.4.0`; after the Play Protect scan/installer confirmation, `dumpsys package mesh.app` showed `versionCode=8` / `versionName=2.4.0`, and the first v2.4.0 launch initialized the service with three wrapped Keystore blobs and encrypted DB/WAL/SHM. Runtime permissions for the historical v2.3.0 launch were granted via adb because it had not been onboarded; preservation of populated data specifically through the production updater was not independently exercised beyond the `adb install -r` migration above |

Not validated in this pass: physical-device BLE/background behavior, independent
cryptographic or protocol review, and real-device battery/performance. See
[Feature status](FEATURE_STATUS.md) for the remaining P1/P2 gaps.

## Emulator validation for 2.3.0

> Historical record: v2.3.0 stored identity seeds in a plaintext app-private
> database (read back via `run-as` during testing). v2.4.0 replaces that with
> SQLCipher encryption and Keystore-wrapped seeds as validated above.

The final v2.3.0 debug APK (`versionCode 7`, `versionName 2.3.0`, 35,797,745
bytes, SHA-256
`a91e56d91cc7b548c7f72cdfad1237dbba34b064a37f0f2420644b72b83f6582`) was
validated on the `Pixel_4` x86_64 emulator (`emulator-5554`, API 37). Onboarding
and the first recovery-code UI pass ran on an earlier v7 build from the same
review branch; the local HTTP updater happy-path and rejection sweep ran on v6
(`2.2.1`) test builds from the review branch. After the launch-check gating and
manifest/validation tightening were added, the final hash above was revalidated
for production auto-update, invalid and valid recovery-code UI flows, About
copy/toggle behavior, and data retention as noted below. The two physical Redmi
phones were not installed on or touched during this run, as requested; radio,
vendor background, and real-inter-device tests remain the recorded
physical-device runs above and were not re-executed for 2.3.0.

| Area | Observed result |
| --- | --- |
| Clean onboarding | Completed on the emulator as `Tester`; app-private database readback matched the displayed Ed25519 fingerprint `A5ABB46B…` and showed legacy `keystore_alias = "app-private"` |
| Invalid recovery code (UI) | Typed `lattice-key:v1:1234:abcd` in **Restore keys** and tapped Restore; the dialog stayed open, the screen showed `INVALID RECOVERY CODE OR RESTORE FAILED`, and the fingerprint `A5ABB46B…` plus database files were unchanged. The final APK kept the dialog open with unchanged fingerprint `D04AB232…` and database file sizes/timestamps after the same invalid input |
| Valid recovery code (UI + FFI) | Entered `lattice-key:v1:` with seeds `0x11`×32 Ed25519 and `0x22`×32 X25519 (144 characters) and tapped Restore; initially the UI fingerprint changed from `A5ABB46B…` to `D04AB232…` with matching seed readback. Re-running on the final APK with the same seeds succeeded, replaced the database files, and readback showed matching 32-byte seeds, `keystore_alias = "app-private"`, and zero peers/messages/relay bundles |
| Updater happy path (local HTTP) | A v6 (`2.2.1`) test build with `-Plattice.updateManifestUrl=http://10.0.2.2:8765/update.json` auto-downloaded the v7 APK from the local test server, verified it, handed it to the system installer, and relaunched as `versionCode=7` / `versionName=2.3.0` with local data intact |
| Updater rejection paths | Each case logged `Rejected update package` (or the manifest/download failure), left `versionCode=6`, and left no files in `files/updates`: SHA-256 mismatch, size mismatch, malformed package, wrong package name, wrong package version (fixture v8 vs manifest v7), wrong signing certificate, missing `sha256`, missing `sizeBytes`, oversized `sizeBytes`, non-local plain-HTTP `apkUrl`, redirect to an insecure URL, and oversized manifest (`Update manifest is too large`) |
| Production default check (pre-release) | On first start before the release was published, the default GitHub `releases/latest/download/update.json` check logged a quiet `Update check failed: Update server returned 404` with no user-facing disruption |
| Production auto-update (final APK) | A v6 (`2.2.1`) test build compiled from the final source with `versionCode 6` and the default production manifest URL was installed over a prior v7 build (`adb install -r -d`). Launch logged `Update available: 2.3.0 (7)`, `Verified update package: 2.3.0 (7)`, and `Opening system installer for 2.3.0`; after Play Protect reported the app safe and the installer completed (`App updated`), `dumpsys package mesh.app` showed `versionCode=7` / `versionName=2.3.0` and the identity seeds/preferences survived |
| Automatic updates toggle (final APK) | About showed `Automatic updates` ON with the new launch-check subtitle and privacy copy. Toggling OFF persisted `auto_update=false` in `lattice_prefs.xml`; force-stop and relaunch left `last_update_check` unchanged, confirming the launch check was skipped. Toggling back ON persisted `auto_update=true` |

The API 37 emulator showed Android's 16 KB page-size compatibility notice for the
debug APK's native libraries (including JNA and ML Kit); it did not block the
flows above, but it is a packaging warning to address before targeting
Android 16+ page-size requirements. During the production installation the
emulator's Google Play Protect also showed its standard "App scan recommended"
interstitial for the previously unseen debug-signed package, completed the scan
with "This app looks safe", and then allowed the install. The final-review
bounds on `versionName` (nonblank, at most 128 characters) and `notes` (at most
2,000 characters) were covered by code review and the valid production update,
not by separate negative fixtures.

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

Debug builds also accept demo-mode extras for isolated UI checks. They are ignored
in release builds:

```powershell
# Simulated peers instead of the live mesh.
adb shell am start -n mesh.app/mesh.ui.MeshDiagnosticActivity --ez lattice_demo true
# Simulated empty network (no discovered nodes) for the Network empty state.
adb shell am start -n mesh.app/mesh.ui.MeshDiagnosticActivity `
  --ez lattice_demo true --ez lattice_demo_empty true
```

Force-stop the app before launching so the new intent extras take effect. To
restore the real mesh, force-stop and launch the activity normally.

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
