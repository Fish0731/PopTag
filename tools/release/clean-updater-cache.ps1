param(
    [Parameter(Mandatory = $true)]
    [string]$InstallRoot,
    [int]$KeepHistory = 2,
    [int]$DownloadRetentionDays = 7,
    [switch]$Apply
)

$ErrorActionPreference = 'Stop'
$updater = Join-Path (Resolve-Path $InstallRoot).Path '.updater'
if (-not (Test-Path $updater)) { throw "Updater directory not found: $updater" }

$targets = @()
$history = Join-Path $updater 'history'
if (Test-Path $history) {
    $targets += Get-ChildItem $history -Directory -Force |
        Sort-Object LastWriteTime -Descending |
        Select-Object -Skip ([Math]::Max(0, $KeepHistory))
}
$cutoff = (Get-Date).AddDays(-$DownloadRetentionDays)
$downloads = Join-Path $updater 'downloads'
if (Test-Path $downloads) {
    $targets += Get-ChildItem $downloads -File -Force | Where-Object { $_.LastWriteTime -lt $cutoff }
}

$bytes = [long]0
foreach ($target in $targets) {
    if ($target.PSIsContainer) {
        $bytes += [long]((Get-ChildItem $target.FullName -Recurse -File -Force -ErrorAction SilentlyContinue | Measure-Object Length -Sum).Sum)
    } else {
        $bytes += [long]$target.Length
    }
}
Write-Host ("Candidates: {0} items, {1:N1} MB" -f $targets.Count, ($bytes / 1MB))
if (-not $Apply) {
    Write-Host 'Dry run only. Re-run with -Apply to remove these updater cache entries.'
    $targets | Select-Object FullName, Length, LastWriteTime
    exit 0
}
foreach ($target in $targets) {
    Remove-Item -LiteralPath $target.FullName -Recurse -Force
}
Write-Host 'Updater cache cleanup completed.'
