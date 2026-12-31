param(
    [string]$Serial = '192.168.2.5:32917',
    [int]$Threads = 4,
    [int]$Beam = 4,
    [string]$Bind = '127.0.0.1:8787',
    [switch]$SkipModels
)

$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$bin = Join-Path $root 'work\tinyasr\target\aarch64-linux-android\release\tinyasr-server'
$modelsDir = Join-Path $root 'work\tinyasr\models'
$remoteDir = '/data/local/tmp/tinyasr'

if (-not (Test-Path $bin)) {
    throw "Missing ARM64 binary: $bin"
}

Write-Host "[1/4] Preparing remote directory $remoteDir"
& adb -s $Serial shell "mkdir -p $remoteDir/models"
if ($LASTEXITCODE -ne 0) { throw 'adb mkdir failed' }

Write-Host "[2/4] Pushing tinyasr-server binary"
& adb -s $Serial push $bin "$remoteDir/tinyasr-server"
if ($LASTEXITCODE -ne 0) { throw 'adb push binary failed' }

if (-not $SkipModels) {
    Write-Host "[3/4] Pushing uncompressed TinyASR models"
    foreach ($f in @('zh.tzf', 'en-ru-uk.tzf', 'silero_vad.onnx', 'tinylid.bin')) {
        $p = Join-Path $modelsDir $f
        if (Test-Path $p) {
            & adb -s $Serial push $p "$remoteDir/models/$f"
            if ($LASTEXITCODE -ne 0) { throw "adb push failed: $f" }
        } else {
            Write-Warning "Skipping missing model: $p"
        }
    }
} else {
    Write-Host "[3/4] Skipping models (--SkipModels)"
}

$startScript = @"
#!/system/bin/sh
killall tinyasr-server 2>/dev/null || pkill -x tinyasr-server 2>/dev/null || true
sleep 0.3
setsid /data/local/tmp/tinyasr/tinyasr-server --bind $Bind --models-dir /data/local/tmp/tinyasr/models --threads $Threads --beam $Beam </dev/null >/data/local/tmp/tinyasr/server.log 2>&1 &
echo `$! > /data/local/tmp/tinyasr/server.pid

"@
$localStart = Join-Path $root 'work\tinyasr\start.sh'
[System.IO.File]::WriteAllText($localStart, ($startScript -replace "`r`n", "`n"), (New-Object System.Text.UTF8Encoding($false)))
& adb -s $Serial push $localStart "$remoteDir/start.sh"
if ($LASTEXITCODE -ne 0) { throw 'adb push start.sh failed' }

Write-Host "[4/4] Setting permissions and starting server"
& adb -s $Serial shell "chmod 755 $remoteDir/tinyasr-server $remoteDir/start.sh && $remoteDir/start.sh"
Start-Sleep -Seconds 2
& adb -s $Serial shell "ps -A | grep tinyasr-server; echo '--- LOG ---'; cat $remoteDir/server.log"
