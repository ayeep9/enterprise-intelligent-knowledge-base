<#
.SYNOPSIS
    启动 Redis 7.x（Docker 单容器模式）。

.DESCRIPTION
    企业智能知识库系统 —— 阶段8「会话管理 / 查询缓存 / 接口限流」的依赖。
    使用 docker\redis-standalone.yml 编排（AOF 持久化 + 命名卷 + 只绑 127.0.0.1）。

    脚本是幂等的：已在运行则直接报告并返回；启动后会轮询 PING，
    确认服务真正可用才返回成功。

.PARAMETER TimeoutSeconds
    等待 PING 通过的最长秒数。Redis 启动通常只需 1-2 秒，首次需先拉取镜像。

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File scripts\start-redis.ps1

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File scripts\stop-redis.ps1

.NOTES
    前置：Docker Desktop 正在运行。
    本文件必须以 UTF-8 **带 BOM** 保存：Windows PowerShell 5.1 会把无 BOM 的 UTF-8
    当作 GBK 解码，导致中文乱码并引发语法解析错误。
#>
[CmdletBinding()]
param(
    [string]$ComposeFile = '',
    [int]$TimeoutSeconds = 120
)

$ErrorActionPreference = 'Stop'

# Windows PowerShell 5.1 在 param() 默认值里取不到 $PSScriptRoot，因此改到脚本体内解析
if (-not $ComposeFile) {
    $scriptDir = if ($PSScriptRoot) { $PSScriptRoot } else { Split-Path -Parent $MyInvocation.MyCommand.Path }
    $repoRoot = Split-Path -Parent $scriptDir
    $ComposeFile = Join-Path $repoRoot 'docker\redis-standalone.yml'
}

$containerName = 'kb-redis'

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
    throw 'Docker 服务端不可用，请确认 Docker Desktop 已启动（本机装在 %LOCALAPPDATA%\Programs\DockerDesktop）'
}

# ---------- 2. 幂等检查 ----------
$running = docker ps --filter "name=^$containerName$" --format '{{.Names}}' 2>$null
if ($running) {
    Write-Host "[Redis] 容器 $containerName 已在运行，跳过启动流程。" -ForegroundColor Yellow
    Write-Host "[Redis] 地址: 127.0.0.1:6379" -ForegroundColor Green
    exit 0
}

# ---------- 3. 启动 ----------
Write-Host "[Redis] 正在启动（首次需要先拉取镜像，可能较慢）..." -ForegroundColor Cyan
docker compose -f $ComposeFile up -d
if ($LASTEXITCODE -ne 0) {
    throw "docker compose up 失败，请检查 Docker Desktop 与网络/镜像源配置"
}

# ---------- 4. 健康检查轮询 ----------
Write-Host "[Redis] 等待 PING 通过（最多 $TimeoutSeconds 秒）..." -ForegroundColor Cyan
$ready = $false
for ($i = 1; $i -le $TimeoutSeconds; $i++) {
    Start-Sleep -Seconds 1
    $state = docker ps --filter "name=^$containerName$" --format '{{.State}}' 2>$null
    if (-not $state) {
        Write-Host "[Redis] 容器已退出，最近日志：" -ForegroundColor Red
        docker logs --tail 30 $containerName
        exit 1
    }
    $pong = docker exec $containerName redis-cli ping 2>$null
    if ($pong -and $pong.Trim() -eq 'PONG') { $ready = $true; break }
    if ($i % 10 -eq 0) {
        Write-Host ("[Redis] 已等待 {0} 秒..." -f $i) -ForegroundColor DarkGray
    }
}

Write-Host ''
if ($ready) {
    Write-Host '[Redis] 启动成功 [OK]' -ForegroundColor Green
    Write-Host '  地址    : 127.0.0.1:6379（仅本机）' -ForegroundColor Green
    Write-Host '  持久化  : AOF everysec' -ForegroundColor Green
    Write-Host '  数据卷  : kb_redis_data（docker volume inspect kb_redis_data）' -ForegroundColor Green
    Write-Host '  策略    : maxmemory 256mb / volatile-lru（代码侧约定所有 key 必须带 TTL）' -ForegroundColor Green
} else {
    Write-Host "[Redis] $TimeoutSeconds 秒内 PING 未通过，请查看日志：docker logs $containerName" -ForegroundColor Red
    exit 1
}
