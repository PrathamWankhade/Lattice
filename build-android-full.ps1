$env:Path = "C:\Program Files\Git\usr\bin;C:\Users\prath\.cargo\bin;C:\Strawberry\c\bin;$env:Path"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
$env:ANDROID_NDK_HOME = "$env:LOCALAPPDATA\Android\Sdk\ndk\30.0.16138531"

# Copy missing Perl modules to Git's Perl vendor_perl
Copy-Item "C:\Strawberry\perl\lib\Locale" "C:\Program Files\Git\usr\share\perl5\vendor_perl\Locale" -Recurse -Force -ErrorAction SilentlyContinue
Copy-Item "C:\Strawberry\perl\lib\ExtUtils" "C:\Program Files\Git\usr\share\perl5\vendor_perl\ExtUtils" -Recurse -Force -ErrorAction SilentlyContinue
Copy-Item "C:\Strawberry\perl\lib\Pod" "C:\Program Files\Git\usr\share\perl5\vendor_perl\Pod" -Recurse -Force -ErrorAction SilentlyContinue

# Build the FFI library
cargo ndk -t arm64-v8a -t x86_64 -o android/app/src/main/jniLibs build --release -p mesh-ffi

# Generate Kotlin bindings
$soFile = Get-ChildItem "android/app/src/main/jniLibs/arm64-v8a/*.so" | Select-Object -First 1
if (-not $soFile) { throw "Compiled .so not found" }
Write-Host "Built library: $($soFile.FullName)" -ForegroundColor Green

cargo run -p mesh-ffi --bin uniffi-bindgen -- generate `
    --library $soFile.FullName `
    --language kotlin `
    --out-dir android/app/src/main/java

Write-Host "M2 native build & Kotlin bindings complete." -ForegroundColor Green
