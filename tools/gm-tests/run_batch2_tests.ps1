# Batch 2 隔离回归测试运行器（可反复执行，绝不触碰真实存档）
# 用法： powershell -ExecutionPolicy Bypass -File "E:\单机\泡泡堂\tests\run_batch2_tests.ps1"
param(
    [string]$GameRoot = "E:\单机\PopTag-2010-Local-v2026.11.24-drawfix",
    [string]$ProjRoot = "E:\单机\泡泡堂"
)
$ErrorActionPreference = "Stop"

$java = Join-Path $GameRoot "runtime\bin\java.exe"
$javac = Join-Path $GameRoot "runtime\bin\javac.exe"
$serverClasses = Join-Path $GameRoot "server\classes"
$serverLibs = Join-Path $GameRoot "server\lib\*"
$buildClasses = Join-Path $ProjRoot "build\classes"

if (-not (Test-Path -LiteralPath $javac)) { throw "javac not found: $javac" }
if (-not (Test-Path -LiteralPath $buildClasses)) { throw "build\classes missing, run build-and-deploy.ps1 first" }

$testOut = Join-Path $env:TEMP "poptag-batch2-test-classes"
if (Test-Path -LiteralPath $testOut) { Remove-Item -LiteralPath $testOut -Recurse -Force }
New-Item -ItemType Directory -Path $testOut -Force | Out-Null

$accountsDir = Join-Path $env:TEMP "poptag-batch2-accounts"
if (Test-Path -LiteralPath $accountsDir) { Remove-Item -LiteralPath $accountsDir -Recurse -Force }
New-Item -ItemType Directory -Path $accountsDir -Force | Out-Null

$cpCompile = "$buildClasses;$serverClasses;$serverLibs"
Write-Host "Compiling Batch2RegressionTest ..."
& $javac --release 21 -encoding UTF-8 -cp $cpCompile -d $testOut (Join-Path $ProjRoot "tests\Batch2RegressionTest.java")
if ($LASTEXITCODE -ne 0) { throw "javac failed: $LASTEXITCODE" }

# CWD MUST be <GameRoot>\server: ServerConfig reads Config.yaml and ClassicMapRegistry probes ..\client\fx.idx
$cpRun = "$testOut;$buildClasses;$serverClasses;$serverLibs"
Write-Host "Running Batch2RegressionTest (accountsDir=$accountsDir) ..."
Push-Location (Join-Path $GameRoot "server")
try {
    & $java "-Dbnbemu.accountsDir=$accountsDir" "-Dfile.encoding=UTF-8" "-Dstdout.encoding=UTF-8" "-Dstderr.encoding=UTF-8" -cp $cpRun Batch2RegressionTest
    $code = $LASTEXITCODE
} finally {
    Pop-Location
}
Write-Host "Batch2RegressionTest exit code = $code"
exit $code
