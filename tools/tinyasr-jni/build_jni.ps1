$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$ndkBin = 'D:\Program Files (x86)\downloads\AndroidSdk\ndk\29.0.14206865\toolchains\llvm\prebuilt\windows-x86_64\bin'
$clang = Join-Path $ndkBin 'aarch64-linux-android28-clang.cmd'
$ar = Join-Path $ndkBin 'llvm-ar.exe'
$strip = Join-Path $ndkBin 'llvm-strip.exe'
$readelf = Join-Path $ndkBin 'llvm-readelf.exe'
$nm = Join-Path $ndkBin 'llvm-nm.exe'

$targetDir = Join-Path $root 'work\tinyasr\jni-target'
$outDir = Join-Path $root 'work\native_libs\arm64-v8a'
$outSo = Join-Path $outDir 'libtinyasr_jni.so'
New-Item -ItemType Directory -Force -Path $targetDir, $outDir | Out-Null

$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER = $clang
$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_AR = $ar

Write-Host '[1/4] Building Rust staticlib tinyasr-jni-core (aarch64-linux-android)...'
& cargo build --manifest-path (Join-Path $PSScriptRoot 'Cargo.toml') --target-dir $targetDir --target aarch64-linux-android --release
if ($LASTEXITCODE -ne 0) { throw 'cargo build failed' }

$staticLib = Join-Path $targetDir 'aarch64-linux-android\release\libtinyasr_jni_core.a'
if (-not (Test-Path $staticLib)) { throw "Missing staticlib: $staticLib" }

Write-Host '[2/4] Linking libtinyasr_jni.so (16 KB page aligned, hidden Rust symbols)...'
$bridge = Join-Path $PSScriptRoot 'jni_bridge.c'
$exports = Join-Path $PSScriptRoot 'exports.map'
& $clang -shared -O2 -fPIC `
    '-Wl,-z,max-page-size=16384' `
    '-Wl,--gc-sections' `
    "-Wl,--version-script=$exports" `
    '-Wl,-soname,libtinyasr_jni.so' `
    $bridge $staticLib -llog -lm -ldl -o $outSo
if ($LASTEXITCODE -ne 0) { throw 'clang link failed' }

Write-Host '[3/4] Stripping debug symbols...'
& $strip --strip-unneeded $outSo
if ($LASTEXITCODE -ne 0) { throw 'llvm-strip failed' }

Write-Host '[4/4] Verifying ELF NEEDED, LOAD alignment, and exported JNI symbols...'
Write-Host '--- NEEDED ---'
& $readelf -d $outSo | Select-String 'NEEDED|SONAME'
Write-Host '--- LOAD ALIGN ---'
& $readelf -l $outSo | Select-String 'LOAD'
Write-Host '--- EXPORTS ---'
& $nm -D --defined-only $outSo
Get-Item $outSo | Select-Object FullName,Length
