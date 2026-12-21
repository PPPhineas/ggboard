$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$files = @(
    (Join-Path $root 'original\base.apk'),
    (Join-Path $root 'original\split_brella_feature_split.apk'),
    (Join-Path $root 'original\split_config.xxhdpi.apk'),
    (Join-Path $root 'original\split_tenoranimation_feature_split.apk')
)
& adb uninstall com.google.android.inputmethod.latin | Out-Null
& adb install-multiple -r @files
if ($LASTEXITCODE -ne 0) { throw '恢复原版 Gboard 失败' }
& adb shell ime enable com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME
& adb shell ime set com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME
Write-Host '已恢复 Google 原版 Gboard（原版签名的 4 个 APK）。'
