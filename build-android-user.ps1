$env:Path = "C:\Program Files\Git\usr\bin;C:\Users\prath\.cargo\bin;C:\Strawberry\c\bin;$env:Path"
$env:PERL5LIB = "/c/Users/prath/openssl_perl_lib"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
$env:ANDROID_NDK_HOME = "$env:LOCALAPPDATA\Android\Sdk\ndk\30.0.16138531"

# Copy Strawberry Perl lib to user-writable location (excluding Config.pm which has version mismatch)
$src = "C:\Strawberry\perl\lib"
$dst = "C:\Users\prath\openssl_perl_lib"
if (-not (Test-Path $dst)) { New-Item -ItemType Directory -Path $dst -Force | Out-Null }
Get-ChildItem $src | Where-Object { $_.Name -ne "Config.pm" } | ForEach-Object {
    Copy-Item $_.FullName (Join-Path $dst $_.Name) -Recurse -Force -ErrorAction SilentlyContinue
}

Write-Host "Perl lib copied. Checking key modules..." -ForegroundColor Cyan
& "C:\Program Files\Git\usr\bin\perl.exe" -e "use Locale::Maketext::Simple; use ExtUtils::MakeMaker; use Pod::Usage; print 'All modules OK\n'"

# Build the FFI library
Write-Host "Building libonebit_ffi.so for Android..." -ForegroundColor Cyan
cargo ndk -t arm64-v8a -t x86_64 -o android/app/src/main/jniLibs build --release -p mesh-ffi

# Generate Kotlin bindings
$soFile = Get-ChildItem "android/app/src/main/jniLibs/arm64-v8a/*.so" | Select-Object -First 1
if (-not $soFile) { throw "Compiled .so not found in jniLibs/arm64-v8a" }
Write-Host "Built library: $($soFile.FullName)" -ForegroundColor Green

cargo run -p mesh-ffi --bin uniffi-bindgen -- generate `
    --library $soFile.FullName `
    --language kotlin `
    --out-dir android/app/src/main/java

Write-Host "M2 native build & Kotlin bindings complete." -ForegroundColor Green
