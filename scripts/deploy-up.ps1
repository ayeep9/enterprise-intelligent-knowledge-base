<#
.SYNOPSIS
    一键启动全栈（MySQL / Redis / Milvus / MinIO / 后端 / 前端）并等待健康检查通过。

.DESCRIPTION
    企业智能知识库系统 —— 阶段10 部署脚本。

    与"用 nohup/后台作业跑 java -jar"的本质区别：本脚本把服务交给 Docker 守护进程托管，
    每个服务都配了 restart: unless-stopped，因此**关闭终端窗口、退出 SSH 会话后服务继续运行**。

    首次执行会构建后端与前端镜像（后端在容器内 Maven 打包，约 2-4 分钟）。

.PARAMETER EnvFile
    环境变量文件，默认 deploy\.env（不存在时自动从 .env.example 复制）。

.PARAMETER NoBuild
    跳过镜像构建（镜像已存在时用，启动更快）。

.PARAMETER PurgeVolume
    【E-05】启动前先 `docker compose down --volumes` 清空数据卷，保证每次都是干净基线。
    集成回归（full-test）前推荐使用：`deploy-up.ps1 -PurgeVolume`。

.PARAMETER TimeoutSeconds
    等待健康检查的总秒数，默认 420 秒（首次构建+初始化 Milvus 较慢）。

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File scripts\deploy-up.ps1

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File scripts\deploy-up.ps1 -NoBuild

.NOTES
    前置：Docker Desktop 正在运行。
    本文件必须以 UTF-8 **带 BOM** 保存（Windows PowerShell 5.1 会把无 BOM 的 UTF-8 当 GBK 解码）。
#>
[CmdletBinding()]
param(
    [string]$EnvFile = '',
    [switch]$NoBuild,
    [switch]$PurgeVolume,
    # 【E-06】叠加 Nacos 编排（deploy/docker-compose.nacos.yml + --profile nacos）
    [switch]$WithNacos,
    [int]$TimeoutSeconds = 420
)

$ErrorActionPreference = 'Stop'

$scriptDir = if ($PSScriptRoot) { $PSScriptRoot } else { Split-Path -Parent $MyInvocation.MyCommand.Path }
$repoRoot = Split-Path -Parent $scriptDir
$deployDir = Join-Path $repoRoot 'deploy'
$composeFile = Join-Path $deployDir 'docker-compose.yml'
$nacosComposeFile = Join-Path $deployDir 'docker-compose.nacos.yml'
# 【E-06】基础编排 + 可选 Nacos override；--profile nacos 只在叠加时需要
$composeArgs = @('-f', $composeFile)
$profileArgs = @()
if ($WithNacos) {
    $composeArgs += @('-f', $nacosComposeFile)
    $profileArgs = @('--profile', 'nacos')
}
if (-not $EnvFile) { $EnvFile = Join-Path $deployDir '.env' }

function Write-Step([string]$text) { Write-Host "`n[部署] $text" -ForegroundColor Cyan }
function Write-Ok([string]$text) { Write-Host "  [OK] $text" -ForegroundColor Green }
function Write-Warn2([string]$text) { Write-Host "  [警告] $text" -ForegroundColor Yellow }

# ---------- 1. 前置检查 ----------
if (-not (Get-Command docker -ErrorAction SilentlyContinue)) {
    throw '未找到 docker 命令，请先安装 Docker Desktop'
}
if (-not (Test-Path $composeFile)) {
    throw "未找到编排文件：$composeFile"
}
docker info --format '{{.ServerVersion}}' | Out-Null
if ($LASTEXITCODE -ne 0) {
    throw 'Docker 服务端不可用。请先启动 Docker Desktop（本机路径：%LOCALAPPDATA%\Programs\DockerDesktop\Docker Desktop.exe）'
}
Write-Ok 'Docker 守护进程可用'

# ---------- 2. 准备 .env ----------
if (-not (Test-Path $EnvFile)) {
    Copy-Item (Join-Path $deployDir '.env.example') $EnvFile
    Write-Warn2 "已从 .env.example 生成 $EnvFile —— 正式环境请修改其中的密码"
}

# 解析 .env 供后续健康检查使用
$envMap = @{}
foreach ($line in Get-Content $EnvFile) {
    if ($line -match '^\s*#' -or $line -notmatch '=') { continue }
    $kv = $line.Split('=', 2)
    $envMap[$kv[0].Trim()] = $kv[1].Trim()
}
$frontendPort = if ($envMap['FRONTEND_PORT']) { $envMap['FRONTEND_PORT'] } else { '8090' }
$backendPort = if ($envMap['BACKEND_PORT']) { $envMap['BACKEND_PORT'] } else { '8081' }
$mysqlPort = if ($envMap['KB_DB_HOST_PORT']) { $envMap['KB_DB_HOST_PORT'] } else { '13306' }
$redisPort = if ($envMap['KB_REDIS_HOST_PORT']) { $envMap['KB_REDIS_HOST_PORT'] } else { '16381' }
$milvusPort = if ($envMap['KB_MILVUS_HOST_PORT']) { $envMap['KB_MILVUS_HOST_PORT'] } else { '19533' }
$minioPort = if ($envMap['KB_MINIO_HOST_PORT']) { $envMap['KB_MINIO_HOST_PORT'] } else { '19003' }

# ---------- 2.5 清卷（E-05：干净基线）----------
if ($PurgeVolume) {
    Write-Step '清空数据卷（docker compose down --volumes），重建干净基线'
    Push-Location $repoRoot
    try {
        docker compose @composeArgs @profileArgs --env-file $EnvFile down --volumes --remove-orphans
        if ($LASTEXITCODE -ne 0) { throw 'docker compose down --volumes 失败' }
    } finally { Pop-Location }
    Write-Ok '数据卷已清空（MySQL / Redis / Milvus / MinIO）'
}

# ---------- 3. 启动 ----------
Write-Step 'docker compose up -d（首次会构建镜像，请耐心等待）'
Push-Location $repoRoot
try {
    if ($NoBuild) {
        docker compose @composeArgs @profileArgs --env-file $EnvFile up -d
    } else {
        docker compose @composeArgs @profileArgs --env-file $EnvFile up -d --build
    }
    if ($LASTEXITCODE -ne 0) {
        throw 'docker compose up 失败，请查看上方输出（常见原因：端口被占用 / 镜像拉取失败）'
    }
} finally {
    Pop-Location
}
Write-Ok '容器已提交启动'

# ---------- 4. 健康检查（E-05：统一走 wait-for-ready.ps1）----------
Write-Step "等待服务就绪（最多 $TimeoutSeconds 秒）"
$waitScript = Join-Path $scriptDir 'wait-for-ready.ps1'
$probes = @(
    "mysql=tcp://127.0.0.1:$mysqlPort",
    "redis=tcp://127.0.0.1:$redisPort",
    "milvus=tcp://127.0.0.1:$milvusPort",
    "minio=http://127.0.0.1:$minioPort/minio/health/live",
    "backend=http://127.0.0.1:$backendPort/api/health/ping",
    "frontend=http://127.0.0.1:$frontendPort/"
)
if ($WithNacos) {
    $nacosPort = if ($envMap['NACOS_PORT']) { $envMap['NACOS_PORT'] } else { '18858' }
    # Nacos 3.x 的 console 拆到 8080，8848 上探 readiness 会 404，改用命名服务 metrics
    $probes = @("nacos=http://127.0.0.1:$nacosPort/nacos/v1/ns/operator/metrics") + $probes
}
$probeFile = Join-Path ([System.IO.Path]::GetTempPath()) ("kb-wait-probes-{0}.txt" -f (Get-Date -Format 'HHmmss'))
Set-Content -Path $probeFile -Value $probes -Encoding UTF8
try {
    & pwsh -NoProfile -ExecutionPolicy Bypass -File $waitScript -ProbeFile $probeFile -TimeoutSeconds $TimeoutSeconds
} finally {
    Remove-Item $probeFile -ErrorAction SilentlyContinue
}
$ready = ($LASTEXITCODE -eq 0)

Write-Step '容器状态'
docker compose @composeArgs @profileArgs --env-file $EnvFile ps

Write-Host ''
if ($ready) {
    Write-Host '=============== 部署完成 ===============' -ForegroundColor Green
    Write-Host "  前端入口   : http://localhost:$frontendPort" -ForegroundColor Green
    Write-Host "  后端直连   : http://localhost:$backendPort" -ForegroundColor Green
    Write-Host "  Swagger    : http://localhost:$backendPort/swagger-ui.html" -ForegroundColor Green
    Write-Host "  MySQL/Redis: 127.0.0.1:$mysqlPort / 127.0.0.1:$redisPort（宿主机跑 full-test 用）" -ForegroundColor Green
    Write-Host '  迁移记录   : SELECT version, script_name, success, executed_at FROM kb_schema_migration ORDER BY version;' -ForegroundColor Green
    Write-Host '  内置账号   : admin / 123456（管理员）　viewer / 123456（只读）' -ForegroundColor Green
    Write-Host ''
    Write-Host '  查看日志   : powershell -ExecutionPolicy Bypass -File scripts\deploy-logs.ps1 [-Service backend]' -ForegroundColor Cyan
    Write-Host '  冒烟测试   : powershell -ExecutionPolicy Bypass -File scripts\deploy-smoke.ps1' -ForegroundColor Cyan
    Write-Host '  停机       : powershell -ExecutionPolicy Bypass -File scripts\deploy-down.ps1' -ForegroundColor Cyan
    Write-Host ''
    Write-Host '  ★ 服务由 Docker 守护进程托管（restart: unless-stopped），关闭终端窗口不会停止服务' -ForegroundColor Yellow
} else {
    Write-Host "部署未在 $TimeoutSeconds 秒内就绪" -ForegroundColor Red
    Write-Host '请查看日志定位：' -ForegroundColor Yellow
    Write-Host "  docker compose @composeArgs @profileArgs --env-file $EnvFile ps" -ForegroundColor Yellow
    Write-Host "  docker compose -f $composeFile --env-file $EnvFile logs --tail=200 backend" -ForegroundColor Yellow
    Write-Host '  迁移失败会打印【E-05 SCHEMA-MIGRATION】版本断点日志' -ForegroundColor Yellow
    exit 1
}
