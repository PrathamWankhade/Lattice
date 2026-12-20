# Android setup and installation

> Build the Rust native library, assemble Lattice with Gradle, and run it on
> physical Android devices.

This guide uses **Windows and PowerShell** examples. Paths are relative to the
repository root unless noted otherwise. The same build stages apply on macOS and
Linux with the corresponding shell and SDK paths.

## Contents

- [Build overview](#build-overview)
- [Prerequisites](#prerequisites)
- [1. Configure JDK 17](#1-configure-jdk-17)
- [2. Configure the Android SDK and NDK](#2-configure-the-android-sdk-and-ndk)
- [3. Build the Rust native libraries](#3-build-the-rust-native-libraries)
- [4. Assemble the Android app](#4-assemble-the-android-app)
- [5. Install and launch](#5-install-and-launch)
- [6. First-run permissions](#6-first-run-permissions)
- [7. Use the app](#7-use-the-app)
- [8. Command-line tools](#8-command-line-tools)
- [9. In-app updates and release assets](#9-in-app-updates-and-release-assets)
- [Troubleshooting](#troubleshooting)
- [Next steps](#next-steps)

## Build overview

Android Studio does not compile the Rust core automatically. A complete build has
two stages:

```text
Rust workspace                         Android project
──────────────                         ───────────────
mesh-ffi                               Compose + Kotlin + BLE
    │                                       │
    ▼                                       ▼
libonebit_ffi.so  ────────────────▶  app-debug.apk
arm64-v8a / armeabi-v7a / x86_64       JNA loads the native library
```

Build the native libraries first, then run Gradle.

For an experienced setup with the SDK, NDK, and JDK already configured:

```powershell
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
cargo install cargo-ndk

cargo ndk -t arm64-v8a -t armeabi-v7a -t x86_64 `
  -o android/app/src/main/jniLibs `
  build --release -p mesh-ffi

Set-Location android
.\gradlew.bat :app:assembleDebug
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

## Prerequisites

| Tool | Required version or configuration | Purpose |
| --- | --- | --- |
| Rust | Stable toolchain; workspace minimum **1.89** | Build the protocol, crypto, DTN, store, and FFI crates |
| `rustup` targets | `aarch64-linux-android`, `armv7-linux-androideabi`, `x86_64-linux-android` | Cross-compile for phones and emulators |
| `cargo-ndk` | Current stable release | Produce Android JNI shared libraries |
| JDK | **17** | Run Gradle 8.9 and compile Java/Kotlin sources |
| Android Studio | Current stable version recommended | SDK management, Gradle sync, device selection, and debugging |
| Android SDK Platform | **35** | `compileSdk` and `targetSdk` |
| Android SDK Build-Tools | 35.x recommended | APK packaging and build tools |
| Android NDK | r27 or newer | Rust Android cross-compilation |
| Gradle wrapper | **8.9**, included in the repository | Reproducible Gradle version; no separate installation needed |
| ADB | Android SDK Platform-Tools | Installation, launch, debug intents, and logs |
| Test hardware | Android **7.0 / API 24** or newer with Bluetooth LE | Real discovery, connection, and DTN testing |

The first build needs internet access to download Rust crates, Gradle, and Android
dependencies. Once installed, **Lattice itself does not require internet access to
exchange messages**.

A physical Bluetooth LE device is required for meaningful transport testing.
Emulator-only verification is limited to build, user-interface, identity
recovery, and updater checks; it does not validate radio range, vendor
background policy, or multi-hop delivery. The v2.4.1 source's
emulator-only validation is recorded in [the testing guide](../docs/TESTING.md);
no physical-phone validation was run for those changes.

## 1. Configure JDK 17

The project uses Java/Kotlin target 17 and Gradle 8.9. Newer Java runtimes,
including Java 25, are not a drop-in replacement for this configuration.

### Android Studio

Open:

**File → Settings → Build, Execution, Deployment → Build Tools → Gradle**

Set **Gradle JDK** to a local JDK 17 installation, then sync the project.

### PowerShell

Example for an Eclipse Temurin installation:

```powershell
$env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-17.0.20.8-hotspot"
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
java -version
```

The version output should begin with `17`.

> **Portable setup note:** `android/gradle.properties` currently contains an
> `org.gradle.java.home` entry for the original development machine. If that path
> does not exist on your computer, update it to your JDK 17 path or remove the
> property and use `JAVA_HOME`. Keep machine-local path changes out of commits.

## 2. Configure the Android SDK and NDK

Install these components through **Android Studio → SDK Manager**:

- Android SDK Platform 35
- Android SDK Build-Tools 35.x
- Android SDK Platform-Tools
- Android NDK (r27 or newer)

Set `ANDROID_HOME` if it is not already defined. The standard Windows location is:

```powershell
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
$env:Path = "$env:ANDROID_HOME\platform-tools;$env:Path"
```

Point `ANDROID_NDK_HOME` at the installed NDK version, for example:

```powershell
$env:ANDROID_NDK_HOME = "$env:ANDROID_HOME\ndk\30.0.16138531"
```

Your installed version may differ. To list available NDK versions:

```powershell
Get-ChildItem "$env:ANDROID_HOME\ndk" -Directory
```

Confirm the tools are visible:

```powershell
adb version
Test-Path $env:ANDROID_NDK_HOME
```

## 3. Build the Rust native libraries

Run all commands in this section from the **repository root**, not from `android/`.

### Install the cross-compilation tools

```powershell
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
cargo install cargo-ndk
```

If Cargo is not on `PATH`, add its bin directory for the current shell:

```powershell
$env:Path = "$env:USERPROFILE\.cargo\bin;$env:Path"
```

### Compile the FFI library

```powershell
cargo ndk --platform 24 `
  -t arm64-v8a `
  -t armeabi-v7a `
  -t x86_64 `
  -o android/app/src/main/jniLibs `
  build --release -p mesh-ffi
```

The first Rust build compiles bundled SQLCipher and LibTomCrypt through the
vendored `libsqlite3-sys` patch and the `sqlcipher-src` crate (no OpenSSL or
system SQLite); Cargo fetches dependencies as usual on the first build. Use
`--platform 24` to match the app's minimum Android API level.

The expected outputs are:

| ABI | Typical target | Expected file |
| --- | --- | --- |
| `arm64-v8a` | Most current physical phones | `android/app/src/main/jniLibs/arm64-v8a/libonebit_ffi.so` |
| `armeabi-v7a` | Older 32-bit Android devices | `android/app/src/main/jniLibs/armeabi-v7a/libonebit_ffi.so` |
| `x86_64` | 64-bit emulators | `android/app/src/main/jniLibs/x86_64/libonebit_ffi.so` |

Verify the artifacts:

```powershell
Get-ChildItem android\app\src\main\jniLibs -Recurse -Filter libonebit_ffi.so
```

> Some `cargo-ndk` versions can emit warnings to stderr and return a non-zero exit
> code after producing the libraries. Verify every expected `.so` file before
> continuing. A missing `arm64-v8a` library is not a successful phone build.

### Optional helper script

From the repository root, the included Windows helper can build Rust and the APK:

```powershell
.\build-android.ps1 -Apk
```

The script auto-selects an NDK when `ANDROID_NDK_HOME` is unset and verifies the
ARM64 output. It also contains development-machine Cargo and JDK paths; review and
adjust those entries for your machine before relying on it. The manual commands in
this guide are the portable reference.

## 4. Assemble the Android app

### Option A: Android Studio

1. Open **the `android/` directory**, not the repository root.
2. Allow Gradle sync to finish.
3. Confirm that Gradle uses JDK 17.
4. Select a connected device.
5. Choose **Run → Run 'app'** or press **Shift+F10**.

Use the checked-in Gradle wrapper. Do not create a new Android project or replace
the wrapper with a locally installed Gradle version.

### Option B: Command line

```powershell
Set-Location android
.\gradlew.bat :app:assembleDebug
```

Expected result:

```text
BUILD SUCCESSFUL
```

APK output:

```text
android/app/build/outputs/apk/debug/app-debug.apk
```

The latest published release is **Lattice v2.4.0** (`versionCode 8`,
`versionName "2.4.0"`). The current source declares **v2.4.1** (`versionCode 9`,
`versionName "2.4.1"`), which has not been published. Both support Android 7.0
(API 24) through Android 15 (API 35). v2.4.0 replaces the native SQLite backend
with bundled SQLCipher/LibTomCrypt and adds the keyed open and Keystore identity
lifecycle, so rebuild the Rust libraries (step 3) for all three ABI targets
before assembling. Native libraries from v2.3.0 or earlier are not compatible
with the v2.4.0 Kotlin code. v2.3.0 added the
`onebit_mesh_node_open_with_seeds` restore FFI call; v2.1.0 changed the native
receipt path; v2.2.x was pure Kotlin.

For test builds, Gradle accepts quoted overrides such as
`"-Plattice.versionCode=7"`, `"-Plattice.versionName=2.3.0"`, and
`"-Plattice.updateManifestUrl=http://10.0.2.2:8765/update.json"`. The checked-in
defaults are `versionCode 9`, `versionName "2.4.1"`, and the GitHub
`update.json` URL described in section 9.

The v2.4.1 source adds a release-signing gate: any `:app` release task requires
private keystore material via Gradle properties `lattice.release.storeFile`,
`lattice.release.storePassword`, `lattice.release.keyAlias`, and
`lattice.release.keyPassword`, or environment variables
`LATTICE_RELEASE_STORE_FILE`, `LATTICE_RELEASE_STORE_PASSWORD`,
`LATTICE_RELEASE_KEY_ALIAS`, and `LATTICE_RELEASE_KEY_PASSWORD`. The build fails
if any value is missing or the keystore file does not exist; there is no
debug-signing fallback. No release keystore, release build, certificate
migration, or v2.4.1 publishing has been performed; the published v2.4.0 assets
remain unchanged and debug-signed.

To build and install in one step with an authorized device connected:

```powershell
.\gradlew.bat :app:installDebug
```

## 5. Install and launch

### Prepare the device

1. Enable **Developer options** on the phone.
2. Enable **USB debugging**.
3. Connect the phone and accept the computer's debugging authorization.
4. Verify the connection:

   ```powershell
   adb devices
   ```

   The device state should be `device`, not `unauthorized` or `offline`.

### Install the APK

From `android/`:

```powershell
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

Alternatively, copy the APK for manual installation:

```powershell
adb push app\build\outputs\apk\debug\app-debug.apk /sdcard/Download/lattice-debug.apk
```

On the phone, open **Files → Downloads → lattice-debug.apk** and allow installation
from the file manager when prompted.

### Xiaomi / MIUI installation

MIUI may require additional Developer options:

- **Install via USB**
- **USB debugging (Security settings)**

If ADB reports `INSTALL_FAILED_USER_RESTRICTED`, enable those options or use the
manual APK-copy method. Some MIUI versions require a Xiaomi account or SIM for the
security setting.

## 6. First-run permissions

Permission requests depend on the Android version.

| Permission | Android version | Why Lattice uses it |
| --- | --- | --- |
| Nearby devices: scan, connect, advertise | Android 12 / API 31 and later | BLE discovery, GATT connections, and advertising |
| Location | All supported versions (BLE scanning on Android 11 / API 30 and earlier; location sharing in chats) | Legacy BLE scanning requirement and opt-in current/live location messages |
| Camera | All supported versions | Scan identity QR codes for verification and take photos for your avatar or chat |
| Notifications | Android 13 / API 33 and later | Display foreground mesh-service status and incoming-message alerts |

On Android 11 and earlier, system Location services may also need to be enabled for
BLE scanning. Lattice reads location only when you explicitly share your current
or live location in a chat; it does not track you in the background. Picking a
photo from the gallery uses the system content picker (`GetContent`) and needs no
storage permission. Internet access is used only for the optional in-app update
check; the mesh itself never depends on it.

Camera access is needed for QR scanning and for taking chat/avatar photos.
Notification denial does not replace the need to keep the foreground service
healthy, but vendor-specific battery and background restrictions can still affect
long-running behavior.

For an offline test:

1. Enable **Airplane mode**.
2. Manually turn **Bluetooth back on**.
3. Keep Lattice open during initial discovery.
4. Wait approximately 30 seconds for advertising, scanning, and presence exchange.

## 7. Use the app

### First run

On first launch Lattice shows a three-page introduction:

1. **What Lattice is** — private, server-free messaging for disconnected places.
2. **How it works** — nearby Bluetooth delivery, store-and-forward when a peer is
   out of range, and what each delivery state means.
3. **Create your identity** — choose an avatar (camera or gallery), enter a
   display name and about line, and note the generated Lattice ID
   (`LT-XXXX-XXXX-XXXX`). The ID is derived from this device's identity key and is
   shown in Settings → Profile and in contact info. The original avatar file
   stays local; a compact JPEG thumbnail is carried inside sealed profile
   envelopes so known peers can show your photo in contact info and chat
   headers, and the name and about line propagate to peers as well. In the
   v2.4.1 source, saving a profile also allocates a monotonic
   `profile_revision` and signs canonical `mesh/profile/v1` bytes; incoming
   profile updates are verified before acceptance and stale revisions, unsigned
   downgrades after a signed revision, tampered signatures, and content
   substitution are rejected. Accepted revision state is local, with no
   key-transparency log or cross-device ordering.

Settings → Profile lets you edit the name, about line, and photo later. Saving
updates signed presence beacons immediately and sends a profile envelope to
known peers. Settings → Appearance switches between System, Light, and Dark.
Settings → Backup writes or restores a user-selected JSON file containing profile,
avatar, chat photos, groups, reactions, pins and message history; identity keys
and recovery codes are not exported.

### Identity backup, restore, and reset

Onboarding generates an Ed25519/X25519 identity and wraps its raw 32-byte seeds
with an Android Keystore AES-GCM key (StrongBox where available, with a TEE
fallback); the wrapped blobs live in app-private SharedPreferences and the seeds
never enter the database. Messages, peers, and relay state live in a
SQLCipher-encrypted database (`databases/mesh_relay.db`) whose random 256-bit
key is wrapped by the same Keystore key. A legacy plaintext database is
migrated on first open and its plaintext file and WAL/journal siblings are
deleted. If the database has an identity row but wrapped seeds are missing, the
service refuses to start rather than silently replacing the identity. SQLCipher
and this integration have not yet had an independent security review. The
published APK is debug-signed and debuggable, so `adb`/`run-as` can read app
files (ciphertext) or instrument the running app; treat it as a development
build.

The published v2.4.0 APK writes raw `lattice-key:v1:` seed codes and its
identity restore/reset wipe removes the database, queued bundles, and Keystore
material while leaving profile/group/chat SharedPreferences and media files.
The v2.4.1 source changes this to:

- **Settings → Identity & keys → Backup keys** prompts for a non-empty
  passphrase (with confirmation and masked fields), then copies
  `lattice-key:v2:pbkdf2-sha256-aes-256-gcm:<iterations>:<salt_hex>:<nonce_hex>:<ciphertext_hex>`
  to the clipboard and shows “treat it like a private key.” New codes use
  PBKDF2-HMAC-SHA256 with a 120,000-iteration default (10,000–300,000 accepted),
  a random 16-byte salt, a 12-byte nonce, and AES-256-GCM with a 128-bit tag
  and AAD `lattice-key:v2`; the clipboard is marked sensitive on Android 13+
  where supported. Anyone who obtains the code and passphrase can impersonate
  this identity and decrypt captured payloads addressed to it, so store it
  offline and clear the clipboard afterward. Legacy `lattice-key:v1:` codes
  remain importable.
- **Restore keys** accepts either a pasted/typed v2 code with its passphrase or
  a legacy `lattice-key:v1:<64-hex-ed25519-seed>:<64-hex-x25519-seed>` code
  (whitespace ignored; both 64-hex fields and non-zero seeds required). Invalid
  or malformed input, a wrong passphrase, or tampered fields is rejected without
  changing the current identity. A valid restore tears down the BLE
  service/node, runs `IdentityChangeWipe` to delete `mesh_relay.db` plus its
  `-wal`/`-shm`/`-journal` siblings; clear known and discovered `lattice_` /
  `mesh_` SharedPreferences and remove `.xml.bak`/`.xml.tmp` sidecars;
  recursively clear `filesDir`, `cacheDir`, `externalCacheDir`, and
  `noBackupFilesDir`; and clear all wrapped Keystore blobs and delete the
  wrapping-key alias. Only `lattice_profile/onboarded_v2` is preserved. The
  service refuses to rebuild if the wipe reports failure; otherwise it wraps the
  supplied seeds with a fresh Keystore key and reopens the node through
  `onebit_mesh_node_open_with_seeds`. Contacts see a changed key and must
  re-verify the restored identity.
- **Reset identity** uses the same teardown/wipe/rebuild path and generates
  fresh identity seeds and a database key before reopening. There is no
  key-rotation protocol, revocation broadcast, forward secrecy, or MLS group
  ratchet; a stolen old identity key can still decrypt previously captured
  traffic.

### Storage, groups, and background limits

- A SQLCipher-encrypted app-private database stores peers, messages, seen
  packet IDs, and queued relay bundles; the database key and identity seeds are
  wrapped by Android Keystore. Relay storage, bundle age/hops, and the
  `seen_packets` dedup horizon are bounded, destinations commit seen IDs only
  after authentication, relays use a bounded in-memory seen cache, and BLE
  outbound queues are bounded per peer. There is still no anti-replay or
  anti-flooding protocol beyond those limits, and no independent security
  review of the storage/crypto integration.
- In the v2.4.1 source, durable delivery, message insert,
  status/seen-ID, custody, transmission-log, receipt-confirmation, and
  local-send updates commit atomically in one SQLite transaction and roll back
  together on failure; updates spanning SQLite, SharedPreferences, and media
  files and the identity wipe/rebuild sequence remain non-atomic. BLE
  advertisements carry a rotating 12-byte token per five-minute epoch instead of
  the stable destination hint, duplicate links are reconciled by authenticated
  presence identity, and scan results never create placeholder peers.
  Reassembly is bounded by per-peer and global quotas, metadata caps, and
  link-origin binding; FFI exports have panic boundaries, fail-closed
  poisoned-lock handling, bounded inputs, and overflow-safe output helpers. No
  independent cryptographic, protocol, FFI, or Android security review has been
  performed, and emulator validation does not establish physical BLE radio or
  background reliability.
- Groups are local fan-out lists, not a group-key protocol. `groupcreate` and
  `groupchat` envelopes carry the group ID, name, and full member list inside
  each sealed point-to-point envelope, sealed separately for each member
  (O(members) traffic and storage). Every member can see the full member list;
  there is no MLS-style membership/ordering or cryptographic revocation, and
  group delivery bars reflect acknowledgements the sender has observed.
- The mesh runs in an Android foreground service (`connectedDevice`) with a wake
  lock, but Doze, vendor battery managers, revoked Bluetooth/Nearby/Location
  permissions, or process death can pause scanning, advertising, or delivery.
  There is no push server, internet wake-up, or delivery guarantee; queued
  bundles are opportunistic and expire by age or hop limit.

### Screens

Original physical-device screenshots from the validation runs are stored in
[`docs/screenshots`](../docs/screenshots).

| Onboarding | Chats | Create group |
| --- | --- | --- |
| <img src="../docs/screenshots/onboarding.png" alt="Onboarding page explaining how Lattice works" width="220"> | <img src="../docs/screenshots/chats-dark.png" alt="Chats inbox in Obsidian dark theme" width="220"> | <img src="../docs/screenshots/create-group.png" alt="Create group bottom sheet" width="220"> |
| **Group conversation** | **Contact info** | **Profile** |
| <img src="../docs/screenshots/group-thread.png" alt="Group conversation thread" width="220"> | <img src="../docs/screenshots/contact-info.png" alt="Contact info with safety number and Lattice ID" width="220"> | <img src="../docs/screenshots/profile.png" alt="Profile editor with avatar photo" width="220"> |

### Navigate

| Destination | Purpose |
| --- | --- |
| **Chats** | Conversation list with pin/clear/delete actions, activity ordering, previews, connectivity, and delivery state; New Message sheet; gear opens Settings |
| **People** | Nearby and cached contacts, search, trust filters, and QR scanning |
| **Network** | Radar, peer selection, link/identity inspection, Message action, and a calm empty state |
| **Groups** | Per-group chats, including built-in `Operation Alpha` broadcast and groups you create |
| **Settings** | Profile, Backup, Appearance, Identity & keys, verification, provisioning, routing, power, custody, logs, About, and updates |

Tapping a conversation header opens **Contact info** (avatar, Lattice ID, safety
number, verification, message/media counts) or **Group info** (group ID, counts,
members). System Back, the back arrow, and the predictive back gesture pop one
screen at a time.

### Verify a contact

Complete peer discovery before verification.

1. On phone A, open **Settings → Identity & keys** and display the identity QR.
2. On phone B, use the QR action in **People**, or open **Settings → Verify with QR**.
3. Scan phone A's code.
4. Compare the displayed peer and safety number using an authentic channel.
5. Tap **Open chat** to jump directly to the conversation, or **Mark verified**
   when in-person comparison succeeds.
6. Confirm that the contact displays the verified indicator.

A QR code for an identity that has never been seen over BLE cannot be verified or
opened yet. Lattice remembers the scanned identity and opens the thread as soon as
the peer's signed beacon arrives. If the safety number does not match, do not
approve the contact.

### Send a direct message

1. Open a contact from Chats, People, or the Network inspector.
2. Enter text and tap Send.
3. Observe the transport state rather than assuming instantaneous delivery.

| State | Interpretation |
| --- | --- |
| **Sent · awaiting receipt** | Sent on a direct link; acknowledgement not yet received |
| **Waiting for connection** | Stored locally for a later contact or relay opportunity |
| **Delivered** | Recipient acknowledgement received; this is not a read receipt |
| **Expired before delivery** | Age or hop budget exhausted before delivery |

Message details contains the packet and custody diagnostics. It is collapsed by
default so normal conversations remain readable.

Long-press a bubble to react, copy, edit your own text, or delete. Sent deletes
and edits travel as sealed control envelopes; **Delete for me** leaves a local
tombstone. Long-press a chat or group card to open contact/group info, pin,
clear history, or delete the conversation. Pinned rows stay on top and the list
reorders when a message, reaction, edit or delete arrives.

### Send rich content

Use the composer actions inside a conversation:

- **Attach** expands Camera, Photos, Location, and Live location. Photos are
  resized to at most 1280 px and stored privately on the sender; the recipient
  receives an inline thumbnail inside the encrypted message. Location cards open
  in your maps app; Live location updates while the conversation is open for up to
  15 minutes.
- **Emoji** opens the offline emoji keyboard. Messages containing only a few emoji
  render enlarged.
- **GIF** opens the built-in animated sticker catalog, which is fully offline.
- **Long-press a message** to react with an emoji; tap the same emoji again to
  remove it. Reactions on direct messages also travel to the other device.

Large rich payloads are split into MTU-sized link fragments automatically,
including when carried by relays. Plain text remains on the original wire format.

### Groups

The Groups tab lists `Operation Alpha` and any groups you create. Create a group
with a name and at least one discovered device; tap a group to open its own chat
and header info. Creating a group sends a sealed `groupcreate` control envelope to
every selected member (store-and-forward when they are out of range), so the
group appears on each member's device immediately — even before any message is
sent — without adding anything to a personal chat. Group messages fan out over
direct links as sealed `groupchat` envelopes (group id, name, member list), and
member devices file the inner body inside that group's thread rather than as a
private chat from the sender.

## 8. Command-line tools

Run these commands with the Android SDK Platform-Tools on `PATH`.

### Launch Lattice

```powershell
adb shell am start -n mesh.app/mesh.ui.MeshDiagnosticActivity
```

### Send a debug-only test message

```powershell
# First eligible connected peer.
adb shell am start -n mesh.app/mesh.ui.MeshDiagnosticActivity `
  --es send_body "hello from ADB"

# Specific recipient Ed25519 identity.
adb shell am start -n mesh.app/mesh.ui.MeshDiagnosticActivity `
  --es send_to "<ed25519-hex>" --es send_body "hello from ADB"
```

The debug driver waits up to 30 seconds for an eligible peer with the required
identity keys.

### Capture logs

```powershell
adb logcat -s OneBitMeshBLE:V MeshNodeWrapper:V AndroidRuntime:E
```

Useful log lines include:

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

Development logs can contain raw Bluetooth addresses, identity prefixes, and message
fragments. Review them before sharing publicly.

## 9. In-app updates and release assets

Builds from v2.3.0 onward default to checking

```text
https://github.com/PrathamWankhade/Lattice/releases/latest/download/update.json
```

at startup (quietly) unless the user disables **Automatic updates** on the About
page. That toggle gates the launch check and automatic download; manual Check
still contacts the configured channel. A failed manual check offers Retry, while
automatic failures stay silent. Override the manifest for a local test build with
`"-Plattice.updateManifestUrl=http://10.0.2.2:8765/update.json"` (cleartext is
allowed only for `localhost`, `127.0.0.1`, `::1`, and the emulator host alias
`10.0.2.2`) or `LATTICE_UPDATE_MANIFEST_URL`; an empty value disables the
startup check and makes manual Check report that no channel is configured.

Each release publishes two assets on the matching GitHub release:

- `Lattice-v<version>-debug.apk` — the debug-signed APK.
- `update.json` — the manifest:

```json
{
  "versionCode": 8,
  "versionName": "2.4.0",
  "apkUrl": "https://github.com/PrathamWankhade/Lattice/releases/download/v2.4.0/Lattice-v2.4.0-debug.apk",
  "sha256": "943a2418d363ffd286a3ffb1fb8c346e455da4f2d3025cd6d73b7fbaa3193602",
  "sizeBytes": 36092601,
  "notes": "optional release notes"
}
```

The updater requires HTTPS (except the local aliases above), re-validates every
redirect (up to five), caps the manifest at 64 KiB, the APK at 200 MiB, and
`notes` at 2,000 characters, and requires `versionCode`, `versionName`,
`apkUrl`, a 64-hex `sha256`, and positive `sizeBytes`. It streams to an
app-private `.part` file under internal `filesDir/updates` (not external or
shared storage), checks `Content-Length` and the exact written byte count, then
verifies SHA-256, the archive's package name (`mesh.app`), its `versionCode`
matching the manifest and being newer than the installed app, and that its
signing certificate set matches the installed app's current signer. Only then
does it expose that one file through `FileProvider` to the system installer.
Rejected or incomplete packages are deleted and logged under `LatticeUpdater`.

Requirements and limits:

- The manifest is not separately signed; its integrity rests on GitHub/TLS.
  The signing-certificate match against the installed app is the final barrier.
- Future updates must be signed with the same certificate. The v2.4.0 release
  APK uses the standard debug keystore (signing-certificate SHA-256
  `0f4705b28754bce34fca8fb0288221eead871cbff9348cb35279b10eadd2064b`);
  protect that keystore and verify the published SHA-256. A different signing
  key requires uninstall and loses app-private data unless backed up.
- In the v2.4.1 source, Gradle release tasks require external private
  keystore material via `lattice.release.*` Gradle properties or
  `LATTICE_RELEASE_*` environment variables and fail if it is missing or the
  keystore file does not exist; there is no fallback to the debug key. No
  release keystore, certificate rotation, release build, or v2.4.1 publishing
  has been performed, and the published v2.4.0 assets remain unchanged and
  debug-signed.
- **v2.2.1 and earlier cannot discover v2.4.0 in-app** because their compiled
  `UPDATE_MANIFEST_URL` was empty. Install `Lattice-v2.4.0-debug.apk` manually
  once (or `adb install -r Lattice-v2.4.0-debug.apk`), after which automatic
  checks work. v2.3.0 and later already check the default manifest and can
  update in-app; installs signed by the same debug key keep existing data (a
  legacy database is encrypted on first v2.4.0 launch).
- Automatic startup failures (offline, DNS, or an unpublished manifest 404)
  are silent and leave the previous UI state. Manual Check reports errors and
  offers Retry. There is no downgrade/rollback flow.
- On devices with Google Play Protect, installing the debug-signed release (or
  a downloaded update) may show Play Protect's standard scan interstitial for an
  app it has not seen before. Let the scan finish and confirm installation; if
  downloading manually, verify the APK's SHA-256 against the release manifest.

## Troubleshooting

| Symptom | Resolution |
| --- | --- |
| `org.gradle.java.home` points to an invalid path | Edit `android/gradle.properties` to reference your JDK 17 installation, or remove the property and configure `JAVA_HOME` |
| Gradle fails on a newer Java runtime | Select JDK 17 in Android Studio and in `JAVA_HOME`; Gradle 8.9 is not configured for Java 25 here |
| `gradlew.bat` is not recognized | Run the command from `android/`, or use `android\gradlew.bat` from the repository root with the appropriate project directory |
| `cargo ndk` is not recognized | Run `cargo install cargo-ndk` and add `$env:USERPROFILE\.cargo\bin` to `PATH` |
| Rust target is missing | Run the `rustup target add ...` command in step 3 |
| NDK cannot be found | Install NDK r27+ and set `ANDROID_NDK_HOME` to the versioned NDK directory |
| `libonebit_ffi.so` missing or `UnsatisfiedLinkError` | Rebuild the native libraries for all three ABIs, confirm the device ABI artifact exists, then clean/rebuild the Android app. Upgrading to v2.4.0 needs rebuilt SQLCipher-based libraries; upgrading from v2.2.1 to v2.3.0 also needed rebuilt libs for `onebit_mesh_node_open_with_seeds` |
| App crashes immediately | Capture `adb logcat -s AndroidRuntime:E OneBitMeshBLE:V MeshNodeWrapper:V` and check native-library loading and permissions |
| No peers appear | Enable Bluetooth, grant Nearby devices, keep both apps open, and wait about 30 seconds. On Android 11 and earlier, also grant Location and enable Location services |
| Service remains disconnected | Check Bluetooth state and runtime permissions, then inspect `OneBitMeshBLE` logs for permission or adapter failures |
| Links form but messages remain pending | Wait for the next sync/acknowledgement cycle, confirm the recipient identity, and inspect link/custody logs. Pending is not proof of loss |
| QR verification says the peer has not been seen | Complete BLE discovery first, then scan again |
| QR scanner closes or cannot open | Enable Camera under Android Settings → Apps → Lattice → Permissions |
| `INSTALL_FAILED_USER_RESTRICTED` on MIUI | Enable Install via USB and USB debugging (Security settings), or copy and install the APK manually |
| Gradle sync downloads for a long time | Initial setup requires internet for Gradle and Compose dependencies. Later builds can reuse the local caches |
| ADB shows `unauthorized` | Unlock the phone and accept the USB-debugging authorization prompt |
| Relay test does not use a relay | Increase A–C separation so they cannot form a direct link, then repeat the controlled A–B–C contact sequence |
| App updates say no channel is configured | This build was compiled with an empty update manifest URL; rebuild with a URL (or the default) |
| App updates fail with a network/HTTP error | Confirm connectivity and that the release has both `update.json` and the APK asset; automatic startup checks fail silently while manual Check shows the error |
| Restore keys says invalid recovery code | Paste the full recovery code with its passphrase (v2.4.1 `lattice-key:v2:pbkdf2-sha256-aes-256-gcm:...`) or a legacy `lattice-key:v1:<64hex>:<64hex>` code with non-zero seeds; a failed parse or wrong passphrase does not change the current identity |
| Update rejected as wrong key/package/version/digest | Ensure the manifest matches the release APK's `versionCode`, `sha256`, `sizeBytes`, package name and signing key; rejected files are deleted |

## Next steps

- Run the complete [two-phone and three-phone acceptance tests](../docs/TESTING.md).
- Review the [system architecture](../docs/ARCHITECTURE.md) before changing transport
  or protocol code.
- Review the [security model](../docs/SECURITY.md) before using Lattice for sensitive
  communication.
- Record the commit, device models, Android versions, permissions, and logs with any
  transport defect report.

---

[← Return to the project overview](../README.md)
