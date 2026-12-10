<#
.SYNOPSIS
    通用就绪等待工具：轮询一组 HTTP/TCP 探针直到全部就绪或超时。

.DESCRIPTION
    【E-05】被 deploy-up.ps1 与 CI 复用。输出统一带 trace 风格前缀：
      INFO / WARN / ERROR，失败时打印定位命令，便于直接复制执行。

.PARAMETER Probe
    探针列表，每项形如 `名称=http://127.0.0.1:8081/api/health/ping` 或 `名称=tcp://127.0.0.1:3306`。

.PARAMETER ProbeFile
    探针文件（每行一个 `名称=目标`）。跨 PowerShell 版本最稳的传参方式，deploy-up.ps1 用它。

.PARAMETER TimeoutSeconds
    总超时，默认 420 秒。

.PARAMETER IntervalSeconds
    轮询间隔，默认 5 秒。

.EXAMPLE
    pwsh -File scripts\wait-for-ready.ps1 -Probe backend=http://127.0.0.1:8081/api/health/ping,mysql=tcp://127.0.0.1:13306

.NOTES
    本文件以 UTF-8 带 BOM 保存（兼容 Windows PowerShell 5.1）。
#>
[CmdletBinding()]
param(
    [string[]]$Probe = @(),
    [string]$ProbeFile = '',
    [int]$TimeoutSeconds = 420,
    [int]$IntervalSeconds = 5
)

$ErrorActionPreference = 'Stop'
$traceId = 'wait-' + ([guid]::NewGuid().ToString('N').Substring(0, 8))

function Write-Log([string]$level, [string]$message) {
    $color = switch ($level) {
        'INFO' { 'Cyan' }
        'WARN' { 'Yellow' }
        'ERROR' { 'Red' }
        default { 'Gray' }
    }
    Write-Host ("[{0}] {1,-5} [{2}] {3}" -f (Get-Date -Format 'HH:mm:ss'), $level, $traceId, $message) -ForegroundColor $color
}

function Test-Probe([string]$spec) {
    $idx = $spec.IndexOf('=')
    if ($idx -lt 1) { return @{ Name = $spec; Ok = $false; Detail = '探针格式非法' } }
    $name = $spec.Substring(0, $idx).Trim()
    $target = $spec.Substring($idx + 1).Trim()
    try {
        if ($target -like 'tcp://*') {
            $hp = $target.Substring(6).Split(':')
            $client = [System.Net.Sockets.TcpClient]::new()
            $null = $client.ConnectAsync($hp[0], [int]$hp[1]).Wait(3000)
            $ok = $client.Connected
            $client.Dispose()
            return @{ Name = $name; Ok = $ok; Detail = if ($ok) { "tcp $target 可连接" } else { "tcp $target 连接超时" } }
        }
        $resp = Invoke-WebRequest -Uri $target -TimeoutSec 8 -UseBasicParsing
        return @{ Name = $name; Ok = ($resp.StatusCode -ge 200 -and $resp.StatusCode -lt 400); Detail = "http $($resp.StatusCode)" }
    } catch {
        return @{ Name = $name; Ok = $false; Detail = $_.Exception.Message }
    }
}

if ($ProbeFile) {
    if (-not (Test-Path $ProbeFile)) { Write-Log 'ERROR' "探针文件不存在：$ProbeFile"; exit 1 }
    $Probe = @(Get-Content $ProbeFile | Where-Object { $_.Trim() -ne '' })
}
if ($Probe.Count -eq 0) { Write-Log 'ERROR' '未提供任何探针（-Probe 或 -ProbeFile）'; exit 1 }

$pending = [System.Collections.Generic.List[string]]::new()
$pending.AddRange([string[]]$Probe)
$deadline = (Get-Date).AddSeconds($TimeoutSeconds)
Write-Log 'INFO' ("开始等待 {0} 个探针，总超时 {1}s，间隔 {2}s" -f $pending.Count, $TimeoutSeconds, $IntervalSeconds)

while ($pending.Count -gt 0 -and (Get-Date) -lt $deadline) {
    foreach ($spec in @($pending)) {
        $r = Test-Probe $spec
        if ($r.Ok) {
            Write-Log 'INFO' ("就绪 {0}（{1}）" -f $r.Name, $r.Detail)
            $pending.Remove($spec)
        } else {
            Write-Log 'WARN' ("未就绪 {0}（{1}）" -f $r.Name, $r.Detail)
        }
    }
    if ($pending.Count -gt 0) { Start-Sleep -Seconds $IntervalSeconds }
}

if ($pending.Count -eq 0) {
    Write-Log 'INFO' '全部探针就绪'
    exit 0
}
Write-Log 'ERROR' ("超时未就绪：{0}" -f ($pending -join ', '))
Write-Log 'ERROR' '定位命令：docker compose -f deploy/docker-compose.yml --env-file deploy/.env ps; docker compose -f deploy/docker-compose.yml --env-file deploy/.env logs --tail=200 backend'
exit 1
