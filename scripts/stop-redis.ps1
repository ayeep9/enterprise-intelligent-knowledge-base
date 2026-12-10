<#
.SYNOPSIS
    停止 Redis 容器。

.DESCRIPTION
    企业智能知识库系统 —— 阶段8 依赖服务的停止脚本。
    默认保留数据卷（kb_redis_data），会话与缓存不会丢失；
    需要彻底清空时加 -RemoveData。

.PARAMETER ComposeFile
    编排文件路径，默认 docker\redis-standalone.yml。

.PARAMETER RemoveData
    同时删除数据卷（会清空全部会话、缓存与查询日志）。

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File scripts\stop-redis.ps1

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File scripts\stop-redis.ps1 -RemoveData

.NOTES
    本文件必须以 UTF-8 **带 BOM** 保存：Windows PowerShell 5.1 会把无 BOM 的 UTF-8
    当作 GBK 解码，导致中文乱码并引发语法解析错误。
#>
[CmdletBinding()]
param(
    [string]$ComposeFile = '',
    [switch]$RemoveData
)

$ErrorActionPreference = 'Stop'

if (-not $ComposeFile) {
    $scriptDir = if ($PSScriptRoot) { $PSScriptRoot } else { Split-Path -Parent $MyInvocation.MyCommand.Path }
    $repoRoot = Split-Path -Parent $scriptDir
    $ComposeFile = Join-Path $repoRoot 'docker\redis-standalone.yml'
}

$containerName = 'kb-redis'

$docker = Get-Command docker -ErrorAction SilentlyContinue
if (-not $docker) {
    throw '未找到 docker 命令，请先安装 Docker Desktop'
}
if (-not (Test-Path $ComposeFile)) {
    throw "未找到编排文件：$ComposeFile"
}

docker compose -f $ComposeFile down | Out-Null
if ($LASTEXITCODE -ne 0) {
    throw 'docker compose down 失败，请确认 Docker Desktop 已启动'
}

if ($RemoveData) {
    docker volume rm kb_redis_data 2>$null | Out-Null
    Write-Host '[Redis] 已停止，数据卷 kb_redis_data 已删除（会话/缓存/查询日志全部清空）' -ForegroundColor Yellow
} else {
    Write-Host '[Redis] 已停止，数据卷 kb_redis_data 保留' -ForegroundColor Green
}
