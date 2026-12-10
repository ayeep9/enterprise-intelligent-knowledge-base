<#
.SYNOPSIS
    停止本地 MinIO 服务。

.DESCRIPTION
    优先按 <InstallDir>\minio.pid 记录的进程号停止；若 PID 文件缺失或进程已变更，
    则回退为「按端口找到监听进程再停止」，保证不会被一个过期的 PID 文件卡住。

.EXAMPLE
    .\stop-minio.ps1
#>
[CmdletBinding()]
param(
    [string]$InstallDir = 'D:\MinIO',
    [int]$ApiPort = 9000
)

$ErrorActionPreference = 'Continue'

$stopped = $false
$pidFile = Join-Path $InstallDir 'minio.pid'

# ---------- 方式一：按 PID 文件 ----------
if (Test-Path $pidFile) {
    $recordedId = (Get-Content $pidFile -ErrorAction SilentlyContinue | Select-Object -First 1)
    $process = Get-Process -Id $recordedId -ErrorAction SilentlyContinue
    if ($process) {
        Write-Host "[MinIO] 按 PID 文件停止进程 PID=$recordedId" -ForegroundColor Cyan
        Stop-Process -Id $recordedId -Force
        $stopped = $true
    } else {
        Write-Host "[MinIO] PID 文件中的进程 $recordedId 不存在，改为按端口查找" -ForegroundColor Yellow
    }
}

# ---------- 方式二：按端口兜底 ----------
if (-not $stopped) {
    $conn = Get-NetTCPConnection -LocalPort $ApiPort -State Listen -ErrorAction SilentlyContinue
    if ($conn) {
        $portProcess = Get-Process -Id $conn.OwningProcess -ErrorAction SilentlyContinue
        if ($portProcess) {
            Write-Host "[MinIO] 按端口 $ApiPort 停止进程 $($portProcess.ProcessName) PID=$($portProcess.Id)" -ForegroundColor Cyan
            Stop-Process -Id $portProcess.Id -Force
            $stopped = $true
        }
    }
}

Remove-Item $pidFile -ErrorAction SilentlyContinue

if ($stopped) {
    Start-Sleep -Seconds 2
    Write-Host "[MinIO] 已停止 [OK]" -ForegroundColor Green
} else {
    Write-Host "[MinIO] 未发现正在运行的 MinIO 进程（端口 $ApiPort 无监听）" -ForegroundColor Yellow
}
