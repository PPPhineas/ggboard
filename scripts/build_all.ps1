param(
    [switch]$Install,
    [switch]$SkipApktoolBuild,
    [switch]$SkipSmali
)

$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path

$androidHome = $env:ANDROID_HOME
if (-not $androidHome) { $androidHome = $env:ANDROID_SDK_ROOT }
if (-not $androidHome) { throw 'ANDROID_HOME / ANDROID_SDK_ROOT 未设置' }
$buildTools = Get-ChildItem (Join-Path $androidHome 'build-tools') -Directory | Sort-Object { [version]$_.Name } -Descending | Select-Object -First 1
$platforms = Get-ChildItem (Join-Path $androidHome 'platforms') -Directory | Sort-Object Name -Descending
$androidJar = Join-Path $platforms[0].FullName 'android.jar'
$zipalign = Join-Path $buildTools.FullName 'zipalign.exe'
$apksigner = Join-Path $buildTools.FullName 'apksigner.bat'
$d8 = Join-Path $buildTools.FullName 'd8.bat'
$apktool = Join-Path $root 'tools\apktool.jar'
$libs = Join-Path $root 'tools\libs\*'
$origBase = Join-Path $root 'original\base.apk'
$work = Join-Path $root 'work'
$dist = Join-Path $root 'dist'
$keyStore = Join-Path $root 'keys\gboard-asr.keystore'

New-Item -ItemType Directory -Force -Path $work, $dist, (Join-Path $dist 'splits'), (Join-Path $root 'keys'), (Join-Path $work 'dex'), (Join-Path $work 'smali'), (Join-Path $work 'dex_patched') | Out-Null

Write-Host '[1/8] 解码 APK（首次运行）'
if (-not (Test-Path (Join-Path $work 'smali\classes1'))) {
    python -c "import zipfile,os,sys; root=sys.argv[1]; z=zipfile.ZipFile(os.path.join(root,'original','base.apk')); [z.extract(n,os.path.join(root,'work','dex')) for n in z.namelist() if n.endswith('.dex')]" $root
    foreach ($i in 1..4) {
        $dex = if ($i -eq 1) { 'classes.dex' } else { "classes$i.dex" }
        & java -cp $libs org.jf.baksmali.Main d (Join-Path $work "dex\$dex") -o (Join-Path $work "smali\classes$i")
        if ($LASTEXITCODE -ne 0) { throw "baksmali failed: $dex" }
    }
}
if (-not (Test-Path (Join-Path $work 'apktool_base\AndroidManifest.xml'))) {
    & java -jar $apktool d -f -s -o (Join-Path $work 'apktool_base') $origBase
    if ($LASTEXITCODE -ne 0) { throw 'apktool decode failed' }
}

if (-not $SkipSmali -or -not (Test-Path (Join-Path $work 'dex_patched\classes.dex')) -or -not (Test-Path (Join-Path $work 'dex_patched\classes4.dex'))) {
    Write-Host '[2/8] 注入 ASR 与剪贴板 hook（smali，仅补丁 classes1）'
    $smaliPatchedC1 = Join-Path $work 'smali_patched\classes1'
    if (Test-Path $smaliPatchedC1) { Remove-Item $smaliPatchedC1 -Recurse -Force }
    New-Item -ItemType Directory -Force -Path (Join-Path $work 'smali_patched') | Out-Null
    Copy-Item (Join-Path $work 'smali\classes1') $smaliPatchedC1 -Recurse
    python (Join-Path $root 'scripts\patch_smali.py') (Join-Path $work 'smali_patched')
    if ($LASTEXITCODE -ne 0) { throw 'patch_smali failed' }

    Write-Host '[3/8] 重新汇编 classes.dex 并复用未改动的 classes2-4.dex'
    & java -Xmx4g -cp $libs org.jf.smali.Main a $smaliPatchedC1 -o (Join-Path $work 'dex_patched\classes.dex')
    if ($LASTEXITCODE -ne 0) { throw 'smali assemble failed: classes1' }
    foreach ($i in 2..4) {
        $dexName = "classes$i.dex"
        $origDex = Join-Path $work "dex\$dexName"
        $dstDex = Join-Path $work "dex_patched\$dexName"
        if (Test-Path $origDex) {
            Copy-Item -Force $origDex $dstDex
        } elseif (-not (Test-Path $dstDex)) {
            & java -Xmx4g -cp $libs org.jf.smali.Main a (Join-Path $work "smali\classes$i") -o $dstDex
            if ($LASTEXITCODE -ne 0) { throw "smali assemble failed: classes$i" }
        }
    }
} else {
    Write-Host '[2/8]-[3/8] 跳过 smali 补丁与重汇编（复用现有 dex_patched）'
}

Write-Host '[4/8] 编译 Java 辅助模块并生成 classes5.dex'
$helperClasses = Join-Path $work 'helper_classes'
$helperDex = Join-Path $work 'helper_dex'
if (Test-Path $helperClasses) { Remove-Item $helperClasses -Recurse -Force }
if (Test-Path $helperDex) { Remove-Item $helperDex -Recurse -Force }
New-Item -ItemType Directory -Force -Path $helperClasses, $helperDex | Out-Null
$sources = Get-ChildItem (Join-Path $root 'src') -Recurse -Filter *.java | ForEach-Object { $_.FullName }
& javac -encoding UTF-8 -source 8 -target 8 -Xlint:-options -classpath $androidJar -d $helperClasses @sources
if ($LASTEXITCODE -ne 0) { throw 'javac failed' }
$classes = Get-ChildItem $helperClasses -Recurse -Filter *.class | ForEach-Object { $_.FullName }
& $d8 --min-api 26 --lib $androidJar --output $helperDex @classes
if ($LASTEXITCODE -ne 0) { throw 'd8 failed' }

Write-Host '[5/8] 修改清单：注册设置 Activity、允许局域网明文 HTTP'
python (Join-Path $root 'scripts\patch_manifest.py') (Join-Path $work 'apktool_base\AndroidManifest.xml')
if ($LASTEXITCODE -ne 0) { throw 'patch_manifest failed' }
$patchedUnsigned = Join-Path $work 'patched_unsigned.apk'
if (-not $SkipApktoolBuild -or -not (Test-Path $patchedUnsigned)) {
    & java -jar $apktool b (Join-Path $work 'apktool_base') -o $patchedUnsigned *> (Join-Path $work 'apktool_build_patched.log')
    if ($LASTEXITCODE -ne 0) { Get-Content (Join-Path $work 'apktool_build_patched.log') -Tail 30; throw 'apktool build failed' }
}

Write-Host '[6/8] 混合打包：保留原始资源表，仅替换 Manifest、5 个 DEX 与内置原生库'
$hybridUnsigned = Join-Path $work 'hybrid_unsigned.apk'
$nativeLibsDir = Join-Path $work 'native_libs'
if (Test-Path $nativeLibsDir) {
    python (Join-Path $root 'scripts\build_hybrid.py') $origBase $patchedUnsigned (Join-Path $work 'dex_patched') (Join-Path $helperDex 'classes.dex') $hybridUnsigned $nativeLibsDir
} else {
    python (Join-Path $root 'scripts\build_hybrid.py') $origBase $patchedUnsigned (Join-Path $work 'dex_patched') (Join-Path $helperDex 'classes.dex') $hybridUnsigned
}
if ($LASTEXITCODE -ne 0) { throw 'build_hybrid failed' }
$hybridAligned = Join-Path $work 'hybrid_aligned.apk'
& $zipalign -P 16 -f 4 $hybridUnsigned $hybridAligned
if ($LASTEXITCODE -ne 0) { throw 'zipalign failed' }
& $zipalign -c -P 16 4 $hybridAligned
if ($LASTEXITCODE -ne 0) { throw 'zipalign verify failed' }

Write-Host '[7/8] 生成/复用签名密钥并签名 APK'
if (-not (Test-Path $keyStore)) {
    & keytool -genkeypair -keystore $keyStore -storepass gboardasr -keypass gboardasr -alias gboardasr -keyalg RSA -keysize 2048 -validity 10000 -dname 'CN=Gboard ASR Patch,O=Local Sandbox,C=CN'
    if ($LASTEXITCODE -ne 0) { throw 'keytool failed' }
}
$baseOut = Join-Path $dist 'ggboard-base.apk'
& $apksigner sign --ks $keyStore --ks-pass pass:gboardasr --key-pass pass:gboardasr --ks-key-alias gboardasr --min-sdk-version 32 --out $baseOut $hybridAligned
if ($LASTEXITCODE -ne 0) { throw 'apksigner base failed' }
$splitNames = @('split_brella_feature_split.apk', 'split_config.xxhdpi.apk', 'split_tenoranimation_feature_split.apk')
foreach ($s in $splitNames) {
    & $apksigner sign --ks $keyStore --ks-pass pass:gboardasr --key-pass pass:gboardasr --ks-key-alias gboardasr --min-sdk-version 32 --out (Join-Path $dist "splits\$s") (Join-Path $root "original\$s")
    if ($LASTEXITCODE -ne 0) { throw "apksigner split failed: $s" }
}
& $apksigner verify --verbose --min-sdk-version 32 $baseOut | Select-Object -First 8

Write-Host '[8/8] 完成'
Write-Host "Base:   $baseOut"
Write-Host "Splits: $(Join-Path $dist 'splits')"

if ($Install) {
    Write-Host '卸载旧 Gboard（会清空原 Gboard 应用数据）并安装修改版…'
    & adb uninstall com.google.android.inputmethod.latin | Out-Null
    $files = @($baseOut) + ($splitNames | ForEach-Object { Join-Path $dist "splits\$_" })
    & adb install-multiple -r @files
    if ($LASTEXITCODE -ne 0) { throw 'adb install-multiple failed' }
    & adb shell pm grant com.google.android.inputmethod.latin android.permission.RECORD_AUDIO
    & adb shell ime enable com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME
    & adb shell ime set com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME
    & adb shell am start -n com.google.android.inputmethod.latin/com.google.android.apps.inputmethod.latin.preference.SettingsActivity
}
