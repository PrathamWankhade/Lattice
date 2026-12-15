# Running Lattice (offline messaging) on Android Studio (M3.2)

This guide assumes Windows and the project at `D:\OneBIt2`.

> **Lattice** is the official product name — the internal package (`mesh.app`),
> Kotlin classes and BLE service UUID stay unchanged for compatibility, but the
> app label, notification, UI and QR format all use "Lattice".

> **M3.2 adds:** Direct messaging with ACK receipts, 3-phone store-and-forward
> relay, Doze survival (wake lock + BLE restart), and persistent Ed25519/X25519
> identity across app restarts.

---

## TL;DR (fastest path)

```powershell
cd D:\OneBIt2
.\build-android.ps1 -Apk
```

Then install one of these ways:

```powershell
# If "Install via USB" is enabled in Developer options:
adb install -r android\app\build\outputs\apk\debug\app-debug.apk
```

or copy it to the phone and tap it:

```powershell
adb push android\app\build\outputs\apk\debug\app-debug.apk /sdcard/Download/onebit-mesh-debug.apk
```

The finished APK is already at:

```
D:\OneBIt2\android\app\build\outputs\apk\debug\app-debug.apk
```

---

## 0. One-time prerequisites

| Tool | Version | Where |
|------|---------|-------|
| Android Studio | latest | installed |
| Android SDK Platform | **35** | SDK Manager → SDK Platforms |
| Android SDK Build-Tools | 35.x | SDK Manager → SDK Tools |
| NDK | 30.0.16138531 (or 27+) | SDK Manager → SDK Tools → NDK |
| Rust | stable | `rustup` |
| cargo-ndk | latest | `cargo install cargo-ndk` |
| Rust Android targets | aarch64 + x86_64 | see below |

```powershell
rustup target add aarch64-linux-android x86_64-linux-android
cargo install cargo-ndk
```

---

## 1. Build the Rust native library (must be done first)

Android Studio does **not** compile Rust. Build `libonebit_ffi.so` before
opening/syncing the Android project.

Open **PowerShell** and run:

```powershell
cd D:\OneBIt2
$env:Path = "C:\Users\prath\.cargo\bin;$env:Path"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
$env:ANDROID_NDK_HOME = "$env:LOCALAPPDATA\Android\Sdk\ndk\30.0.16138531"

cargo ndk -t arm64-v8a -t x86_64 -o android/app/src/main/jniLibs build --release -p mesh-ffi
```

Verify these two files exist:

```
android\app\src\main\jniLibs\arm64-v8a\libonebit_ffi.so
android\app\src\main\jniLibs\x86_64\libonebit_ffi.so
```

> `cargo ndk` sometimes exits with code 1 in PowerShell even when the build
> succeeded. Trust the files in `jniLibs\`, not the exit code.

---

## 2. Open the correct folder in Android Studio

**Important:** open `D:\OneBIt2\android`, not `D:\OneBIt2`.

1. Android Studio → **File → Close Project**
2. Welcome screen → **Open**
3. Navigate to `D:\OneBIt2\android` and select that folder
4. Click **OK / Open**
5. Wait for **Gradle sync** to finish

The project uses the Gradle wrapper (`gradlew.bat`, Gradle 8.9) that is
checked into `android/`. Do not create a new project.

---

## 3. Set the Gradle JDK (only if Android Studio complains)

`File → Settings → Build, Execution, Deployment → Build Tools → Gradle`

Set **Gradle JDK** to **17**:

```
C:\Program Files\Eclipse Adoptium\jdk-17.0.20.8-hotspot
```

> Gradle 8.9 does **not** run on Java 25. The Android Studio bundled JBR on
> this machine is Java 25, so the project pins JDK 17 in
> `android/gradle.properties` (`org.gradle.java.home`).

Then `File → Sync Project with Gradle Files`.

If sync still fails because of a stale JDK path, close Android Studio and
delete:

```
D:\OneBIt2\android\.gradle\config.properties
```

---

## 4. Prepare the phone (Xiaomi / MIUI needs two extra toggles)

1. Settings → About phone → tap **Build number** 7 times
2. Settings → System → Developer options → **USB debugging = ON**
3. Settings → System → Developer options → **Install via USB = ON**  ← required on MIUI
4. Settings → System → Developer options → **USB debugging (Security settings) = ON**  ← required on MIUI
5. Plug the phone into USB and tap **Allow** on the phone
6. Turn **Airplane mode ON**, then manually turn **Bluetooth ON**
7. Settings → Location → **Location = ON** (Android 11 still needs this for BLE scans)
8. (Recommended) keep the screen unlocked during the first test

> Without step 3/4 MIUI rejects `adb install` with
> `INSTALL_FAILED_USER_RESTRICTED: Install canceled by user`.
> On MIUI 12.5 "Install via USB" may require being signed into a Xiaomi
> account and having a SIM card inserted.
>
> If you cannot enable it, copy the APK to the phone and tap it in the
> **File Manager** instead:
>
> ```powershell
> adb push D:\OneBIt2\android\app\build\outputs\apk\debug\app-debug.apk /sdcard/Download/onebit-mesh-debug.apk
> ```
>
> then open **Files → Downloads → onebit-mesh-debug.apk → Install** and allow
> "Install unknown apps" for the file manager.

For the full mesh test you need **two phones**.

---

## 5. Run the app

1. In Android Studio's device dropdown (top toolbar) select your phone
2. Click the green **Run ▶** button (or `Shift+F10`)

On first launch Android asks for:

- **Nearby devices** (Bluetooth scan/connect/advertise) → Allow
- **Camera** → Allow (needed for QR verification)
- **Notifications** → Allow

The app opens the **Lattice - offline messaging** screen.

---

## 6. What you should see

```
Lattice - offline messaging
Service: Connected
Our Ed25519: 3f9a... 
Nearby peers (0)
```

Within ~30 seconds of a second phone running the app nearby:

```
Nearby peers (1)
Pixel-7   Trust: TOFU (unverified)   Safety number: A1B2C3
[QR code]  [Scan their QR]  [Verify]
```

---

## 7. Verify a peer (QR + safety number)

1. On phone A, look at the peer card for phone B. It shows a 6-character
   safety number and a QR code labelled **"Your QR for B"**.
2. On phone B, tap **Scan their QR** and point the camera at phone A's screen.
3. Both phones derive the same 60-bit safety number
   (`BLAKE3(sorted(edA, edB))` truncated).
4. If the numbers match, confirm **Mark verified**. The peer's trust level
   changes from TOFU (1) to Verified (2).

You can also compare the 6-character codes verbally and tap **Verify**.

---

## 8. Command-line alternative

From `D:\OneBIt2\android`:

```powershell
$env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-17.0.20.8-hotspot"
$env:Path = "$env:JAVA_HOME\bin;$env:Path"

.\gradlew.bat assembleDebug
.\gradlew.bat installDebug
```

APK output:

```
android\app\build\outputs\apk\debug\app-debug.apk
```

Launch it:

```powershell
adb shell am start -n mesh.app/mesh.ui.MeshDiagnosticActivity
```

Logs:

```powershell
adb logcat -s OneBitMeshBLE MeshNodeWrapper AndroidRuntime
```

---

## 9. Troubleshooting

| Symptom | Cause / fix |
|---------|-------------|
| `Could not find org.jetbrains.kotlin:kotlin-gradle-plugin:1.10.0` | Old build files. This repo now uses Kotlin 1.9.24 declared in `settings.gradle`. Sync again. |
| `Invalid Gradle JDK configuration` | Delete `android\.gradle\config.properties`, then pick the bundled JetBrains Runtime in Settings → Gradle. |
| `gradlew.bat is not recognized` | Run it from `D:\OneBIt2\android`, not from the repo root. |
| `libonebit_ffi.so not found` / `UnsatisfiedLinkError` | Rebuild step 1, then **Build → Clean Project** and Run again. |
| `No peers discovered` | Both phones need Bluetooth ON, **Location ON** (Android 11), and the app in the foreground. Wait 30 s; presence beacons are periodic. |
| `Service: Disconnected` | Bluetooth permission denied or Bluetooth off. Re-open the app and allow **Nearby devices**. |
| App crashes on launch | Check `adb logcat -s AndroidRuntime` and confirm the `.so` matches the phone ABI (arm64 for real phones). |
| `Scan QR` opens then closes | Camera permission denied. Re-enable it in Android Settings → Apps → Lattice → Permissions. |
| `INSTALL_FAILED_USER_RESTRICTED` on `adb install` | MIUI. Enable Developer options → **Install via USB** and **USB debugging (Security settings)**, or install by tapping the APK in the phone's Files app. |
| Gradle sync downloads forever | First sync downloads Gradle 8.9 + Compose; needs internet. Later builds are offline-capable. |

---

## 10. Two-phone test checklist (M2 + M3.1)

Phone **A** and phone **B**, both with the app installed and open.

1. **Service starts** — both screens show `Service: Connected`.
2. **Advertising/scanning** — Logcat (`adb logcat -s OneBitMeshBLE`) shows
   `BLE Advertising started` and `BLE Scanner started` on both.
3. **Dual-role connect** — within ~30 s one log line appears:
   `[Central] Won tie-breaker (...) connecting to ...` or
   `[Central] Fallback connecting to ... after Peripheral wait`.
   The other phone logs `[Peripheral] Peer connected: ...`.
4. **MTU** — `Negotiated MTU=...` (typically 247 or 517).
5. **CCCD gate** — `[Central] Link ready` and
   `[Peripheral] Central subscribed to TX notifications`.
6. **Presence beacon** — the peer list changes from
   `Nearby peers (0)` to `Nearby peers (1)` and shows the other phone's
   model name with `Trust: TOFU (unverified)`.
7. **Safety number** — both phones show the *same* 6-character code for the
   other peer (this proves the symmetric BLAKE3 safety number).
8. **QR verify** — on phone B tap **Scan their QR**, point at phone A's
   `Your QR for ...` code. The dialog shows the same safety number. Tap
   **Mark verified**. The peer card changes to `Verified` (trust level 2).
9. **Persistence** — force-stop and reopen the app on B; the verified peer is
   still listed as `Verified`.

If step 6 never happens, check that both phones have Bluetooth **and**
Location enabled and that the app was granted **Nearby devices**.

### New in M3.2: messaging + ACK

10. **Send a DM** — in the **Messenger** section, select a peer, type a
    message and tap **Send**. The message appears with `⏳ pending`.
11. **Delivery receipt** — within ~30 s (next Bloom sync) the status changes
    to `✓ delivered` and the other phone shows the message with `received`.
12. **Relay** — with three phones A–B–C: A and B connect, B and C connect,
    then send from A to C. B stores-and-forwards the bundle without internet.
13. **Identity persistence** — force-stop and reopen; the Ed25519 prefix at
    the top and the safety numbers stay the same.

Logcat for the new paths:
```
adb logcat -s OneBitMeshBLE:V MeshNodeWrapper:V
```
Look for `Delivered message from`, `Delivery receipt for`, `WakeLock
acquired`, `BLE restart tick`.

---

## 11. Architecture reminder

- **Kotlin** owns permissions, BLE GATT server/client, advertising/scanning,
  MTU negotiation, the per-peer single-flight write queue, and the UI.
- **Rust** (`libonebit_ffi.so`) owns the codec, Ed25519 presence signatures,
  DTN router/store, and safety-number hashing. It is reached through JNA
  (`MeshNodeWrapper.kt`), which binds the plain C ABI exported by
  `crates/ffi/src/lib.rs`.
- **Advertising layout**: primary packet = 128-bit service UUID; scan response
  = 12-byte service data (`dest_hint[8] + nonce[4]`), which fits the 31-byte
  legacy limit.
