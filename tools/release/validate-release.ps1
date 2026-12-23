param(
    [Parameter(Mandatory = $true)]
    [string]$ReleaseRoot,
    [string]$ExpectedVersion
)

$ErrorActionPreference = 'Stop'
$root = (Resolve-Path $ReleaseRoot).Path
$manifestPath = Join-Path $root 'manifest.json'
if (-not (Test-Path $manifestPath)) { throw "Missing manifest.json in $root" }
$manifest = Get-Content $manifestPath -Raw | ConvertFrom-Json
if ($ExpectedVersion -and $manifest.version -ne $ExpectedVersion) {
    throw "Version mismatch. Expected $ExpectedVersion, found $($manifest.version)."
}

$forbidden = Get-ChildItem $root -Recurse -File -Force |
    Where-Object { $_.Extension.ToLowerInvariant() -in @('.log', '.pid', '.dmp', '.bak', '.pcap', '.pcapng') }
if ($forbidden) {
    $forbidden | ForEach-Object { Write-Error "Release contains forbidden generated file: $($_.FullName)" }
    throw 'Release validation failed because generated files are present.'
}

$missing = @()
$mismatch = @()
foreach ($property in $manifest.files.PSObject.Properties) {
    $relative = $property.Name.Replace('/', '\')
    $path = Join-Path $root $relative
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) {
        $missing += $relative
        continue
    }
    $actual = (Get-FileHash $path -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($actual -ne $property.Value.ToLowerInvariant()) { $mismatch += $relative }
}
if ($missing.Count -or $mismatch.Count) {
    if ($missing.Count) { Write-Host ('Missing files: ' + ($missing -join ', ')) }
    if ($mismatch.Count) { Write-Host ('Hash mismatches: ' + ($mismatch -join ', ')) }
    throw 'Release manifest validation failed.'
}

Write-Host "Release validation passed. Version=$($manifest.version), files=$($manifest.files.PSObject.Properties.Count)"
