param(
    [string]$Ip = '',
    [string]$ClientDir = '',
    [switch]$Restore
)

$ErrorActionPreference = 'Stop'

function Resolve-ClientDir([string]$Explicit) {
    if ($Explicit) {
        if (-not (Test-Path -LiteralPath (Join-Path $Explicit 'CA.exe'))) {
            throw "指定的客户端目录下未找到 CA.exe: $Explicit"
        }
        return (Resolve-Path -LiteralPath $Explicit).Path
    }
    $candidates = @(
        $PSScriptRoot,
        (Join-Path $PSScriptRoot 'client'),
        (Join-Path (Split-Path $PSScriptRoot -Parent) 'client'),
        (Join-Path (Split-Path (Split-Path $PSScriptRoot -Parent) -Parent) 'client')
    )
    foreach ($c in $candidates) {
        if ($c -and (Test-Path -LiteralPath (Join-Path $c 'CA.exe'))) {
            return (Resolve-Path -LiteralPath $c).Path
        }
    }
    throw "未自动找到包含 CA.exe 的 client 目录。请将本工具复制到游戏根目录或 client 目录，或传入 -ClientDir <路径>。"
}

function Test-ValidIPv4([string]$Value) {
    if ($Value -notmatch '^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$') { return $false }
    foreach ($part in $Value.Split('.')) {
        $n = [int]$part
        if ($n -lt 0 -or $n -gt 255) { return $false }
        if ($part.Length -gt 1 -and $part.StartsWith('0')) { return $false }
    }
    return $true
}

function Get-IPv4Bytes([string]$Value) {
    return [byte[]]($Value.Split('.') | ForEach-Object { [byte][int]$_ })
}

function Detect-CurrentIp([string]$Dir) {
    $marker = Join-Path $Dir '.poptag-server-ip'
    if (Test-Path -LiteralPath $marker) {
        $saved = (Get-Content -LiteralPath $marker -Raw).Trim()
        if (Test-ValidIPv4 $saved) { return $saved }
    }
    $ssd = Join-Path $Dir 'multisvr.ssd'
    if (Test-Path -LiteralPath $ssd) {
        $bytes = [IO.File]::ReadAllBytes($ssd)
        if ($bytes.Length -ge 0x32) {
            $detected = "$($bytes[0x2E]).$($bytes[0x2F]).$($bytes[0x30]).$($bytes[0x31])"
            if (Test-ValidIPv4 $detected) { return $detected }
        }
    }
    return '127.0.0.1'
}

function Ensure-Backup([string]$FilePath) {
    $bak = "$FilePath.ipbak"
    if (-not (Test-Path -LiteralPath $bak)) {
        Copy-Item -LiteralPath $FilePath -Destination $bak
    }
    return $bak
}

function Find-Bytes([byte[]]$Data, [byte[]]$Pattern, [int]$StartIndex = 0) {
    $limit = $Data.Length - $Pattern.Length
    for ($i = $StartIndex; $i -le $limit; $i++) {
        $match = $true
        for ($j = 0; $j -lt $Pattern.Length; $j++) {
            if ($Data[$i + $j] -ne $Pattern[$j]) { $match = $false; break }
        }
        if ($match) { return $i }
    }
    return -1
}

function Patch-BinaryFile([string]$FilePath, [string]$OldIp, [string]$NewIp, [switch]$Ascii, [switch]$Utf16) {
    $bak = Ensure-Backup $FilePath
    $data = [IO.File]::ReadAllBytes($bak)
    $asciiCount = 0
    $utf16Count = 0

    if ($Ascii) {
        $oldBytes = [Text.Encoding]::ASCII.GetBytes($OldIp) + [byte]0
        $newBytes = [Text.Encoding]::ASCII.GetBytes($NewIp)
        $pos = 0
        while ($true) {
            $idx = Find-Bytes $data $oldBytes $pos
            if ($idx -lt 0) { break }
            $nulEnd = $idx + $OldIp.Length
            while ($nulEnd -lt $data.Length -and $data[$nulEnd] -eq 0) { $nulEnd++ }
            $maxStrLen = ($nulEnd - $idx) - 1
            if ($newBytes.Length -gt $maxStrLen) {
                throw "$([IO.Path]::GetFileName($FilePath)) 在偏移 0x$($idx.ToString('X')) 处槽位最大仅支持 $maxStrLen 字节，无法原地写入 '$NewIp' ($($newBytes.Length) 字节)。请使用更短的 IPv4（例如 <= $maxStrLen 字符）。"
            }
            $slotLen = [Math]::Max($oldBytes.Length, $newBytes.Length + 1)
            for ($k = 0; $k -lt $slotLen; $k++) {
                $data[$idx + $k] = if ($k -lt $newBytes.Length) { $newBytes[$k] } else { [byte]0 }
            }
            $asciiCount++
            $pos = $idx + $slotLen
        }
    }

    if ($Utf16) {
        $oldBytes = [Text.Encoding]::Unicode.GetBytes($OldIp) + [byte[]]@(0, 0)
        $newBytes = [Text.Encoding]::Unicode.GetBytes($NewIp)
        $pos = 0
        while ($true) {
            $idx = Find-Bytes $data $oldBytes $pos
            if ($idx -lt 0) { break }
            $nulEnd = $idx + ($OldIp.Length * 2)
            while ($nulEnd + 1 -lt $data.Length -and $data[$nulEnd] -eq 0 -and $data[$nulEnd + 1] -eq 0) { $nulEnd += 2 }
            $maxChars = [int](($nulEnd - $idx) / 2) - 1
            if ($NewIp.Length -gt $maxChars) {
                throw "$([IO.Path]::GetFileName($FilePath)) 在偏移 0x$($idx.ToString('X')) 处 UTF-16 槽位最大仅支持 $maxChars 字符，无法写入 '$NewIp'。"
            }
            $slotByteLen = [Math]::Max($oldBytes.Length, $newBytes.Length + 2)
            for ($k = 0; $k -lt $slotByteLen; $k++) {
                $data[$idx + $k] = if ($k -lt $newBytes.Length) { $newBytes[$k] } else { [byte]0 }
            }
            $utf16Count++
            $pos = $idx + $slotByteLen
        }
    }

    if ($asciiCount -gt 0 -or $utf16Count -gt 0) {
        [IO.File]::WriteAllBytes($FilePath, $data)
    }
    return [PSCustomObject]@{ Ascii = $asciiCount; Utf16 = $utf16Count }
}

function Patch-MultisvrSsd([string]$FilePath, [string]$NewIp) {
    if (-not (Test-Path -LiteralPath $FilePath)) { return 0 }
    $bak = Ensure-Backup $FilePath
    $data = [IO.File]::ReadAllBytes($bak)
    if ($data.Length -lt 0x32) {
        Write-Warning "multisvr.ssd 长度异常 ($($data.Length) 字节)，已跳过。"
        return 0
    }
    $ipBytes = Get-IPv4Bytes $NewIp
    for ($k = 0; $k -lt 4; $k++) { $data[0x2E + $k] = $ipBytes[$k] }
    [IO.File]::WriteAllBytes($FilePath, $data)
    return 1
}

$dir = Resolve-ClientDir $ClientDir

if ($Restore) {
    $restored = 0
    Get-ChildItem -LiteralPath $dir -Recurse -Filter '*.ipbak' | ForEach-Object {
        $orig = $_.FullName.Substring(0, $_.FullName.Length - 6)
        Copy-Item -LiteralPath $_.FullName -Destination $orig -Force
        Write-Host "[还原] $($orig.Substring($dir.Length).TrimStart('\'))"
        $restored++
    }
    $marker = Join-Path $dir '.poptag-server-ip'
    if (Test-Path -LiteralPath $marker) { Remove-Item -LiteralPath $marker -Force }
    Write-Host "完成，共还原 $restored 个文件。"
    exit 0
}

$currentIp = Detect-CurrentIp $dir
$baseIp = $currentIp
$bakSsd = Join-Path $dir 'multisvr.ssd.ipbak'
if (Test-Path -LiteralPath $bakSsd) {
    $b = [IO.File]::ReadAllBytes($bakSsd)
    if ($b.Length -ge 0x32) {
        $bakDetected = "$($b[0x2E]).$($b[0x2F]).$($b[0x30]).$($b[0x31])"
        if (Test-ValidIPv4 $bakDetected) { $baseIp = $bakDetected }
    }
}

Write-Host "=================================================="
Write-Host "   PopTag 2010 客户端服务器地址修改工具"
Write-Host "=================================================="
Write-Host "客户端目录: $dir"
Write-Host "当前地址  : $currentIp (原始备份基准: $baseIp)"
Write-Host ""

if (-not $Ip) {
    $Ip = (Read-Host "请输入目标服务器 IPv4（例如 192.168.1.10 或 127.0.0.1，直接回车取消）").Trim()
    if (-not $Ip) {
        Write-Host "已取消。"
        exit 0
    }
}

if (-not (Test-ValidIPv4 $Ip)) {
    throw "无效的 IPv4 地址: '$Ip'（示例: 127.0.0.1 或 192.168.1.10）"
}

$caRunning = Get-Process -Name 'CA' -ErrorAction SilentlyContinue
if ($caRunning) {
    throw "检测到游戏客户端 CA.exe 正在运行，请先关闭游戏再修改服务器地址。"
}

$targets = @(
    @{ File = 'CA.exe'; Ascii = $true; Utf16 = $false },
    @{ File = 'NMCOSrv.exe'; Ascii = $true; Utf16 = $false },
    @{ File = 'nmconew.dll'; Ascii = $true; Utf16 = $true },
    @{ File = 'nmcogame.dll'; Ascii = $false; Utf16 = $true }
)
foreach ($t in $targets) {
    $p = Join-Path $dir $t.File
    if (Test-Path -LiteralPath $p) {
        $res = Patch-BinaryFile $p $baseIp $Ip -Ascii:$t.Ascii -Utf16:$t.Utf16
        Write-Host "[$($t.File)] 替换 ASCII=$($res.Ascii) 处, UTF-16LE=$($res.Utf16) 处"
    }
}

$ssdCount = Patch-MultisvrSsd (Join-Path $dir 'multisvr.ssd') $Ip
if ($ssdCount -gt 0) {
    Write-Host "[multisvr.ssd] 已更新偏移 0x2E 的 4 字节 IPv4 -> $Ip (端口 3838 保留)"
}

$cfg = Join-Path $dir 'NMDATA\Server.cfg'
if (Test-Path -LiteralPath $cfg) {
    $bak = Ensure-Backup $cfg
    $txt = [IO.File]::ReadAllText($bak)
    [IO.File]::WriteAllText($cfg, $txt.Replace($baseIp, $Ip))
    Write-Host "[NMDATA\Server.cfg] 已同步更新"
}

Set-Content -LiteralPath (Join-Path $dir '.poptag-server-ip') -Value $Ip -Encoding ascii
Write-Host ""
Write-Host "修改成功！服务器地址已设为: $Ip"
Write-Host "若连接远端服，请直接双击 client\CA.exe 启动游戏（不要运行 Start.cmd）。"
Write-Host "如需恢复原始文件，请运行: patch_client_ip.ps1 -Restore"
