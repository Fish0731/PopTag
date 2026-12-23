param(
    [Parameter(Mandatory = $true)]
    [string]$ReleaseRoot,
    [string]$Version
)

$ErrorActionPreference = 'Stop'
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
if ([string]::IsNullOrWhiteSpace($Version)) {
    $Version = (Get-Content (Join-Path $repoRoot 'version.json') -Raw | ConvertFrom-Json).version
}

$root = (Resolve-Path $ReleaseRoot).Path
$files = [ordered]@{}
Get-ChildItem $root -Recurse -File -Force |
    Where-Object { $_.Name -ne 'manifest.json' } |
    ForEach-Object {
        $relative = $_.FullName.Substring($root.Length + 1).Replace('\', '/')
        $files[$relative] = (Get-FileHash $_.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
    }

$manifest = [ordered]@{
    schema = 1
    version = $Version
    generatedAtUtc = [DateTime]::UtcNow.ToString('o')
    files = $files
}
$manifest | ConvertTo-Json -Depth 5 | Set-Content (Join-Path $root 'manifest.json') -Encoding UTF8
Write-Host "Wrote $($files.Count) file hashes to $root\manifest.json"
