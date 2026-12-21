param([switch]$Clean)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$files = @(
    (Join-Path $root 'dist\ggboard-base.apk'),
    (Join-Path $root 'dist\splits\split_brella_feature_split.apk'),
    (Join-Path $root 'dist\splits\split_config.xxhdpi.apk'),
    (Join-Path $root 'dist\splits\split_tenoranimation_feature_split.apk')
)
if ($Clean) {
    & adb uninstall com.google.android.inputmethod.latin | Out-Null
}
& adb install-multiple -r @files
if ($LASTEXITCODE -ne 0) { throw '安装失败：如果设备上是 Google 原版签名，请加 -Clean 先卸载原版（会清空 Gboard 数据）' }
& adb shell pm grant com.google.android.inputmethod.latin android.permission.RECORD_AUDIO
& adb shell ime enable com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME
& adb shell ime set com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME
& adb shell am start -n com.google.android.inputmethod.latin/com.google.android.apps.inputmethod.latin.preference.SettingsActivity
