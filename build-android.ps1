# Builds the Rust native library for Android and optionally the debug APK.
#
#   .\build-android.ps1            # Rust .so only
#   .\build-android.ps1 -Apk       # Rust .so + Gradle assembleDebug
#
param(
    [switch]$Apk
)

$ErrorActionPreference = "Stop"

# 1. Cargo on PATH
$env:Path = "C:\Users\prath\.cargo\bin;$env:Path"

# 2. Android SDK / NDK
if (-not $env:ANDROID_HOME) {
    $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
}
if (-not $env:ANDROID_NDK_HOME) {
    $ndkDir = Get-ChildItem "$env:ANDROID_HOME\ndk" -Directory |
              Sort-Object Name -Descending |
              Select-Object -First 1
    if (-not $ndkDir) { throw "No NDK found in $env:ANDROID_HOME\ndk. Install NDK r27+ first." }
    $env:ANDROID_NDK_HOME = $ndkDir.FullName
}
Write-Host "Using NDK: $env:ANDROID_NDK_HOME" -ForegroundColor Cyan

# 3. Cross-compile the FFI library for phones (arm64 + 32-bit ARM, for
#    devices like the Redmi 9 whose Android userland is armeabi-v7a only)
#    and emulators (x86_64).
#    cargo-ndk sometimes writes warnings to stderr and returns a non-zero exit
#    code even when the .so files were produced, so verify the output instead of
#    trusting the exit code.
$jniOut = "android\app\src\main\jniLibs"
$prevEap = $ErrorActionPreference
$ErrorActionPreference = "Continue"
cargo ndk -t arm64-v8a -t armeabi-v7a -t x86_64 -o $jniOut build --release -p mesh-ffi
$ErrorActionPreference = $prevEap

$soFile = Get-ChildItem "$jniOut\arm64-v8a\*.so" -ErrorAction SilentlyContinue | Select-Object -First 1
if (-not $soFile) { throw "Compiled .so not found in $jniOut\arm64-v8a" }
Write-Host "Built library: $($soFile.FullName)" -ForegroundColor Green

# 4. Optional APK build. Gradle 8.9 needs JDK 17, not the Java 25 JBR.
if ($Apk) {
    $jdk17 = "C:\Program Files\Eclipse Adoptium\jdk-17.0.20.8-hotspot"
    if (Test-Path $jdk17) {
        $env:JAVA_HOME = $jdk17
        $env:Path = "$env:JAVA_HOME\bin;$env:Path"
    }

    Push-Location android
    try {
        .\gradlew.bat assembleDebug --no-daemon
        Write-Host "APK: android\app\build\outputs\apk\debug\app-debug.apk" -ForegroundColor Green
    } finally {
        Pop-Location
    }
}

Write-Host "Done." -ForegroundColor Green
