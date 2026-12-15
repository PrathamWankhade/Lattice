$env:Path = "C:\Program Files\Git\usr\bin;C:\Users\prath\.cargo\bin;C:\Strawberry\c\bin;$env:Path"
$env:PERL5LIB = "/c/Users/prath/openssl_perl_pure"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
$env:ANDROID_NDK_HOME = "$env:LOCALAPPDATA\Android\Sdk\ndk\30.0.16138531"

# Copy ONLY pure Perl .pm files from Strawberry Perl (skip .dll XS modules and Config.pm)
$src = "C:\Strawberry\perl\lib"
$dst = "C:\Users\prath\openssl_perl_pure"
if (-not (Test-Path $dst)) { New-Item -ItemType Directory -Path $dst -Force | Out-Null }

# Recursively copy only .pm, .pod, .pl files (pure Perl), skip .dll, .xs, etc.
Get-ChildItem $src -Recurse | Where-Object {
    !$_.PSIsContainer -and ($_.Extension -eq '.pm' -or $_.Extension -eq '.pod' -or $_.Extension -eq '.pl') -and $_.Name -ne 'Config.pm'
} | ForEach-Object {
    $relPath = $_.FullName.Substring($src.Length)
    $destPath = Join-Path $dst $relPath
    $destDir = Split-Path $destPath -Parent
    if (-not (Test-Path $destDir)) { New-Item -ItemType Directory -Path $destDir -Force | Out-Null }
    Copy-Item $_.FullName $destPath -Force -ErrorAction SilentlyContinue
}

Write-Host "Pure Perl modules copied. Testing..." -ForegroundColor Cyan
& "C:\Program Files\Git\usr\bin\perl.exe" -e "use Locale::Maketext::Simple; use Pod::Usage; print 'Pure Perl modules OK\n'" 2>&1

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
