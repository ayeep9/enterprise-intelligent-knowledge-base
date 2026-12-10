<#
.SYNOPSIS
    启动本地 MinIO 对象存储服务（Windows 原生版，无需 Docker）。

.DESCRIPTION
    企业智能知识库系统 —— 阶段3「文档上传与元数据管理」的存储依赖。
    以单节点单磁盘模式启动：
      数据目录    : -DataDir（默认 D:\MinIO\data）
      日志        : <InstallDir>\logs\minio.out.log / minio.err.log
      API 端口    : -ApiPort（默认 9000，供后端 minio-java SDK 连接）
      控制台端口  : -ConsolePort（默认 9001，浏览器管理界面）

    默认后台启动（隐藏窗口）并在启动后轮询健康检查，确认服务真正可用才返回。

.PARAMETER Foreground
    前台运行，直接在当前窗口输出日志，便于排查启动问题（Ctrl+C 退出）。

.EXAMPLE
    .\start-minio.ps1
    后台启动并等待健康检查通过。

.EXAMPLE
    .\start-minio.ps1 -Foreground
    前台启动，实时看日志。

.NOTES
    ★ 版本要求：必须使用「许可证变更前」的社区版（GNU AGPLv3），例如
      RELEASE.2025-04-22T22-12-26Z。下载地址：
      https://dl.minio.org.cn/server/minio/release/windows-amd64/archive/minio.RELEASE.2025-04-22T22-12-26Z

      切勿使用 dl.min.io/aistor/ 下的新版：那是 MinIO AIStor，无有效许可证时会输出
      "running in offline mode, All S3 operations are denied"，本项目完全无法使用。

    停止服务请执行同目录下的 stop-minio.ps1

    本文件必须以 UTF-8 **带 BOM** 保存：Windows PowerShell 5.1 会把无 BOM 的 UTF-8
    当作 GBK 解码，导致中文注释乱码并引发语法解析错误。
#>
[CmdletBinding()]
param(
    [string]$InstallDir = 'D:\MinIO',
    [string]$DataDir = 'D:\MinIO\data',
    [int]$ApiPort = 9000,
    [int]$ConsolePort = 9001,
    [string]$AccessKey = '',
    [string]$SecretKey = '',
    [int]$WaitSeconds = 60,
    [switch]$Foreground
)

$ErrorActionPreference = 'Stop'

if (-not $AccessKey -or -not $SecretKey) {
    $AccessKey = $env:MINIO_ROOT_USER
    $SecretKey = $env:MINIO_ROOT_PASSWORD
}
if (-not $AccessKey -or -not $SecretKey) {
    throw '请通过 -AccessKey/-SecretKey 或环境变量 MINIO_ROOT_USER/MINIO_ROOT_PASSWORD 提供对象存储凭据（不要使用默认值）'
}
# ---------- 1. 校验可执行文件 ----------
$exe = Join-Path $InstallDir 'minio.exe'
if (-not (Test-Path $exe)) {
    throw "未找到 $exe。请先从 https://dl.min.io/aistor/minio/release/windows-amd64/minio.exe 下载 minio.exe 并放入 $InstallDir"
}

# ---------- 2. 准备目录 ----------
$logDir = Join-Path $InstallDir 'logs'
New-Item -ItemType Directory -Force -Path $DataDir, $logDir | Out-Null

# ---------- 3. 端口占用检查（幂等：重复执行不会起第二个实例） ----------
function Test-PortListening {
    param([int]$Port)
    $conn = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue
    return [bool]$conn
}

if (Test-PortListening -Port $ApiPort) {
    Write-Host "[MinIO] 端口 $ApiPort 已在监听，服务应已启动，跳过启动流程。" -ForegroundColor Yellow
    Write-Host "[MinIO] API   : http://127.0.0.1:$ApiPort" -ForegroundColor Green
    Write-Host "[MinIO] 控制台: http://127.0.0.1:$ConsolePort" -ForegroundColor Green
    exit 0
}

# ---------- 4. 环境变量（子进程继承）：MinIO 只认这两个变量作为 root 凭据 ----------
$env:MINIO_ROOT_USER = $AccessKey
$env:MINIO_ROOT_PASSWORD = $SecretKey

$minioArgs = @(
    'server', $DataDir,
    '--address', ":$ApiPort",
    '--console-address', ":$ConsolePort"
)

Write-Host "[MinIO] 版本信息：" -ForegroundColor Cyan
& $exe --version | Select-Object -First 1

if ($Foreground) {
    Write-Host "[MinIO] 前台启动，数据目录 $DataDir" -ForegroundColor Cyan
    Write-Host "[MinIO] API http://127.0.0.1:$ApiPort   控制台 http://127.0.0.1:$ConsolePort" -ForegroundColor Green
    & $exe @minioArgs
    exit $LASTEXITCODE
}

# ---------- 5. 后台启动 ----------
$stdout = Join-Path $logDir 'minio.out.log'
$stderr = Join-Path $logDir 'minio.err.log'
$proc = Start-Process -FilePath $exe -ArgumentList $minioArgs -WorkingDirectory $InstallDir `
    -RedirectStandardOutput $stdout -RedirectStandardError $stderr `
    -WindowStyle Hidden -PassThru

$proc.Id | Set-Content -Path (Join-Path $InstallDir 'minio.pid') -Encoding ascii
Write-Host "[MinIO] 已启动后台进程 PID=$($proc.Id)，等待健康检查..." -ForegroundColor Cyan

# ---------- 6. 健康检查轮询：确认真的可用再返回，避免"启动了但没起来"的假成功 ----------
$liveUrl = "http://127.0.0.1:$ApiPort/minio/health/live"
$ready = $false
for ($i = 1; $i -le $WaitSeconds; $i++) {
    Start-Sleep -Seconds 1
    if ($proc.HasExited) {
        Write-Host "[MinIO] 进程已退出（exit=$($proc.ExitCode)），错误日志尾部：" -ForegroundColor Red
        if (Test-Path $stderr) { Get-Content $stderr -Tail 20 }
        exit 1
    }
    try {
        $resp = Invoke-WebRequest -Uri $liveUrl -TimeoutSec 3 -UseBasicParsing
        if ($resp.StatusCode -eq 200) { $ready = $true; break }
    } catch {
        # 服务尚未就绪，继续等待
    }
}

Write-Host ''
if ($ready) {
    Write-Host "[MinIO] 启动成功 [OK]" -ForegroundColor Green
    Write-Host "  API 端点   : http://127.0.0.1:$ApiPort" -ForegroundColor Green
    Write-Host "  管理控制台 : http://127.0.0.1:$ConsolePort" -ForegroundColor Green
    Write-Host "  访问密钥   : $AccessKey" -ForegroundColor Green
    Write-Host "  数据目录   : $DataDir" -ForegroundColor Green
    Write-Host "  日志       : $stdout" -ForegroundColor Green
} else {
    Write-Host "[MinIO] $WaitSeconds 秒内健康检查未通过，请查看日志：$stdout / $stderr" -ForegroundColor Red
    exit 1
}
