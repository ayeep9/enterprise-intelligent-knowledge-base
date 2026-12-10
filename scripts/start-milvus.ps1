<#
.SYNOPSIS
    启动 Milvus standalone 向量库（Docker 单容器模式）。

.DESCRIPTION
    企业智能知识库系统 —— 阶段5「向量入库与召回」的依赖。
    使用 docker\milvus-standalone.yml 编排（Milvus 自带嵌入式 etcd + 本地文件存储，
    因此只需要一个容器，不依赖独立 etcd / MinIO 容器）。

    脚本是幂等的：已在运行则直接报告并返回；启动后会轮询健康检查，
    确认服务真正可用才返回成功。

.PARAMETER TimeoutSeconds
    等待健康检查通过的最长秒数。Milvus 首次启动需要初始化存储，通常要 30-60 秒。

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File scripts\start-milvus.ps1

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File scripts\stop-milvus.ps1

.NOTES
    前置：Docker Desktop 正在运行。
    本文件必须以 UTF-8 **带 BOM** 保存：Windows PowerShell 5.1 会把无 BOM 的 UTF-8
    当作 GBK 解码，导致中文乱码并引发语法解析错误。
#>
[CmdletBinding()]
param(
    [string]$ComposeFile = '',
    [int]$TimeoutSeconds = 180
)

$ErrorActionPreference = 'Stop'

# Windows PowerShell 5.1 在 param() 默认值里取不到 $PSScriptRoot，因此改到脚本体内解析
if (-not $ComposeFile) {
    $scriptDir = if ($PSScriptRoot) { $PSScriptRoot } else { Split-Path -Parent $MyInvocation.MyCommand.Path }
    $repoRoot = Split-Path -Parent $scriptDir
    $ComposeFile = Join-Path $repoRoot 'docker\milvus-standalone.yml'
}

$containerName = 'kb-milvus'

# ---------- 1. 前置检查 ----------
$docker = Get-Command docker -ErrorAction SilentlyContinue
if (-not $docker) {
    throw '未找到 docker 命令，请先安装并启动 Docker Desktop'
}
if (-not (Test-Path $ComposeFile)) {
    throw "未找到编排文件：$ComposeFile"
}
docker info --format '{{.ServerVersion}}' | Out-Null
if ($LASTEXITCODE -ne 0) {
    throw 'Docker 服务端不可用，请确认 Docker Desktop 已启动'
}

# ---------- 2. 幂等检查 ----------
$running = docker ps --filter "name=^$containerName$" --format '{{.Names}}' 2>$null
if ($running) {
    Write-Host "[Milvus] 容器 $containerName 已在运行，跳过启动流程。" -ForegroundColor Yellow
    Write-Host "[Milvus] gRPC: 127.0.0.1:19530   健康检查: http://127.0.0.1:9091/healthz" -ForegroundColor Green
    exit 0
}

# ---------- 3. 启动 ----------
Write-Host "[Milvus] 正在启动（首次需要先拉取镜像，可能较慢）..." -ForegroundColor Cyan
docker compose -f $ComposeFile up -d
if ($LASTEXITCODE -ne 0) {
    throw "docker compose up 失败，请检查 Docker Desktop 与网络/镜像源配置"
}

# ---------- 4. 健康检查轮询 ----------
Write-Host "[Milvus] 等待健康检查通过（最多 $TimeoutSeconds 秒）..." -ForegroundColor Cyan
$healthUrl = 'http://127.0.0.1:9091/healthz'
$ready = $false
for ($i = 1; $i -le $TimeoutSeconds; $i++) {
    Start-Sleep -Seconds 1
    $state = docker ps --filter "name=^$containerName$" --format '{{.State}}' 2>$null
    if (-not $state) {
        Write-Host "[Milvus] 容器已退出，最近日志：" -ForegroundColor Red
        docker logs --tail 30 $containerName
        exit 1
    }
    try {
        $resp = Invoke-WebRequest -Uri $healthUrl -TimeoutSec 3 -UseBasicParsing
        if ($resp.StatusCode -eq 200) { $ready = $true; break }
    } catch {
        # 尚未就绪，继续等待
    }
    if ($i % 15 -eq 0) {
        Write-Host ("[Milvus] 已等待 {0} 秒..." -f $i) -ForegroundColor DarkGray
    }
}

Write-Host ''
if ($ready) {
    Write-Host '[Milvus] 启动成功 [OK]' -ForegroundColor Green
    Write-Host '  gRPC 端点  : 127.0.0.1:19530' -ForegroundColor Green
    Write-Host '  健康检查   : http://127.0.0.1:9091/healthz' -ForegroundColor Green
    Write-Host '  数据卷     : kb_milvus_data（docker volume inspect kb_milvus_data）' -ForegroundColor Green
} else {
    Write-Host "[Milvus] $TimeoutSeconds 秒内健康检查未通过，请查看日志：docker logs $containerName" -ForegroundColor Red
    exit 1
}
