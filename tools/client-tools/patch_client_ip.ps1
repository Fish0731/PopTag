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

function Assert-ClientProcessesStopped {
    $running = @()
    foreach ($procName in @('CA', 'NMCOSrv')) {
        $p = Get-Process -Name $procName -ErrorAction SilentlyContinue
        if ($p) { $running += "$procName.exe" }
    }
    if ($running.Count -gt 0) {
        throw "检测到客户端进程正在运行 ($($running -join ', '))，请先关闭游戏及登录器进程再操作。"
    }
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

# 在内存中预计算二进制补丁（不写盘）。
# 说明：
# - 客户端主表（CA.exe 6 处、NMCOSrv.exe 0x6C41C、nmconew.dll ASCII 0x150940 + 8 处 UTF-16LE 美服表、
#   nmcogame.dll 8 处 UTF-16LE 美服表）槽位均为 15～23 字符，支持全部合法 IPv4（7～15 字符）。
# - 另有 3 处原版遗留短槽位（NMCOSrv.exe 0x6BB40 仅 11 字节 invite 内联拷贝回退；
#   nmconew.dll 0x14300C 与 nmcogame.dll 0x39CC4 仅 13 字符，属于未使用的韩服表末尾 127.0.0.1）。
#   当目标 IP 长度超过这些短槽位时，跳过短槽位并保留核心 15 字符槽位正常替换；若整份文件无任何可用槽位则报错。
function Prepare-BinaryPatch([string]$FilePath, [string]$OldIp, [string]$NewIp, [switch]$Ascii, [switch]$Utf16, [switch]$Required) {
    $bak = "$FilePath.ipbak"
    $srcPath = if (Test-Path -LiteralPath $bak) { $bak } else { $FilePath }
    $data = [IO.File]::ReadAllBytes($srcPath)
    $asciiCount = 0
    $utf16Count = 0
    $skippedShort = New-Object System.Collections.Generic.List[string]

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
                $skippedShort.Add("ASCII@0x$($idx.ToString('X'))(上限${maxStrLen}B)")
                $pos = $nulEnd
                continue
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
                $skippedShort.Add("UTF16@0x$($idx.ToString('X'))(上限${maxChars}字)")
                $pos = $nulEnd
                continue
            }
            $slotByteLen = [Math]::Max($oldBytes.Length, $newBytes.Length + 2)
            for ($k = 0; $k -lt $slotByteLen; $k++) {
                $data[$idx + $k] = if ($k -lt $newBytes.Length) { $newBytes[$k] } else { [byte]0 }
            }
            $utf16Count++
            $pos = $idx + $slotByteLen
        }
    }

    if ($Required -and $asciiCount -eq 0 -and $utf16Count -eq 0) {
        $detail = if ($skippedShort.Count -gt 0) { "（全部命中槽位均过短: $($skippedShort -join ', ')）" } else { "（未找到基准地址 '$OldIp'）" }
        throw "$([IO.Path]::GetFileName($FilePath)) 未能替换任何槽位$detail，已中止且未改动任何文件。"
    }

    return [PSCustomObject]@{
        Path         = $FilePath
        BackupPath   = $bak
        SourcePath   = $srcPath
        Data         = $data
        Ascii        = $asciiCount
        Utf16        = $utf16Count
        SkippedShort = $skippedShort.ToArray()
        ShouldWrite  = ($asciiCount -gt 0 -or $utf16Count -gt 0)
    }
}

function Prepare-MultisvrSsd([string]$FilePath, [string]$NewIp) {
    if (-not (Test-Path -LiteralPath $FilePath)) { return $null }
    $bak = "$FilePath.ipbak"
    $srcPath = if (Test-Path -LiteralPath $bak) { $bak } else { $FilePath }
    $data = [IO.File]::ReadAllBytes($srcPath)
    if ($data.Length -lt 0x32) {
        Write-Warning "multisvr.ssd 长度异常 ($($data.Length) 字节)，已跳过。"
        return $null
    }
    $ipBytes = Get-IPv4Bytes $NewIp
    for ($k = 0; $k -lt 4; $k++) { $data[0x2E + $k] = $ipBytes[$k] }
    return [PSCustomObject]@{
        Path        = $FilePath
        BackupPath  = $bak
        SourcePath  = $srcPath
        Data        = $data
        ShouldWrite = $true
    }
}

function Write-FileAtomic([string]$TargetPath, [byte[]]$Bytes) {
    $tmp = "$TargetPath.iptmp.$([Guid]::NewGuid().ToString('N'))"
    try {
        [IO.File]::WriteAllBytes($tmp, $Bytes)
        Move-Item -LiteralPath $tmp -Destination $TargetPath -Force
    } finally {
        if (Test-Path -LiteralPath $tmp) {
            Remove-Item -LiteralPath $tmp -Force -ErrorAction SilentlyContinue
        }
    }
}

$dir = Resolve-ClientDir $ClientDir

if ($Restore) {
    Assert-ClientProcessesStopped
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

Assert-ClientProcessesStopped

# 阶段 1：全部文件先在内存中预校验与构造补丁（任一失败不会改动磁盘上的任何文件）
$targets = @(
    @{ File = 'CA.exe'; Ascii = $true; Utf16 = $false; Required = $true },
    @{ File = 'NMCOSrv.exe'; Ascii = $true; Utf16 = $false; Required = $false },
    @{ File = 'nmconew.dll'; Ascii = $true; Utf16 = $true; Required = $true },
    @{ File = 'nmcogame.dll'; Ascii = $false; Utf16 = $true; Required = $false }
)
$plannedBinaries = New-Object System.Collections.Generic.List[object]
foreach ($t in $targets) {
    $p = Join-Path $dir $t.File
    if (Test-Path -LiteralPath $p) {
        $plan = Prepare-BinaryPatch $p $baseIp $Ip -Ascii:$t.Ascii -Utf16:$t.Utf16 -Required:$t.Required
        $plannedBinaries.Add($plan)
    }
}

$plannedSsd = Prepare-MultisvrSsd (Join-Path $dir 'multisvr.ssd') $Ip

$plannedCfg = $null
$cfg = Join-Path $dir 'NMDATA\Server.cfg'
if (Test-Path -LiteralPath $cfg) {
    $bak = "$cfg.ipbak"
    $srcPath = if (Test-Path -LiteralPath $bak) { $bak } else { $cfg }
    $txt = [IO.File]::ReadAllText($srcPath)
    $plannedCfg = [PSCustomObject]@{
        Path        = $cfg
        BackupPath  = $bak
        Data        = [Text.Encoding]::UTF8.GetBytes($txt.Replace($baseIp, $Ip))
        ShouldWrite = $true
    }
}

# 阶段 2：先创建缺失的 .ipbak 备份，再统一落盘；若写入中途失败自动按本次写前快照精确回滚
$writtenItems = New-Object System.Collections.Generic.List[object]
$createdBackups = New-Object System.Collections.Generic.List[string]
$allWriteItems = New-Object System.Collections.Generic.List[object]
foreach ($item in $plannedBinaries) {
    if ($item.ShouldWrite) { $allWriteItems.Add($item) }
}
if ($plannedSsd -and $plannedSsd.ShouldWrite) { $allWriteItems.Add($plannedSsd) }
if ($plannedCfg -and $plannedCfg.ShouldWrite) { $allWriteItems.Add($plannedCfg) }

try {
    foreach ($item in $allWriteItems) {
        if (-not (Test-Path -LiteralPath $item.BackupPath)) {
            Copy-Item -LiteralPath $item.Path -Destination $item.BackupPath
            $createdBackups.Add($item.BackupPath)
        }
    }
    foreach ($item in $allWriteItems) {
        $prevBytes = [IO.File]::ReadAllBytes($item.Path)
        Write-FileAtomic $item.Path $item.Data
        $writtenItems.Add([PSCustomObject]@{ Path = $item.Path; PrevBytes = $prevBytes })
    }
} catch {
    foreach ($item in $writtenItems) {
        try { Write-FileAtomic $item.Path $item.PrevBytes } catch {}
    }
    foreach ($bakPath in $createdBackups) {
        if (Test-Path -LiteralPath $bakPath) {
            Remove-Item -LiteralPath $bakPath -Force -ErrorAction SilentlyContinue
        }
    }
    throw "写入文件失败，已自动回滚本次改动: $($_.Exception.Message)"
}

foreach ($plan in $plannedBinaries) {
    $name = [IO.Path]::GetFileName($plan.Path)
    $msg = "[$name] 替换 ASCII=$($plan.Ascii) 处, UTF-16LE=$($plan.Utf16) 处"
    if ($plan.SkippedShort.Count -gt 0) {
        $msg += "（已跳过非核心短槽位: $($plan.SkippedShort -join ', ')）"
    }
    Write-Host $msg
}
if ($plannedSsd) {
    Write-Host "[multisvr.ssd] 已更新偏移 0x2E 的 4 字节 IPv4 -> $Ip (端口 3838 保留)"
}
if ($plannedCfg) {
    Write-Host "[NMDATA\Server.cfg] 已同步更新"
}

Set-Content -LiteralPath (Join-Path $dir '.poptag-server-ip') -Value $Ip -Encoding ascii
Write-Host ""
Write-Host "修改成功！服务器地址已设为: $Ip"
Write-Host "若连接远端服，请直接双击 client\CA.exe 启动游戏（不要运行 Start.cmd）。"
Write-Host "如需恢复原始文件，请运行: patch_client_ip.ps1 -Restore"
