<#
.SYNOPSIS
    停止 Milvus 容器。

.DESCRIPTION
    执行 docker compose down 停止并移除容器，但**保留数据卷**，
    因此下次启动后向量数据仍在。如需彻底清理数据，额外执行：
        docker volume rm kb_milvus_data

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File scripts\stop-milvus.ps1
#>
[CmdletBinding()]
param(
    [string]$ComposeFile = '',
    [switch]$RemoveData
)

$ErrorActionPreference = 'Continue'

if (-not $ComposeFile) {
    $scriptDir = if ($PSScriptRoot) { $PSScriptRoot } else { Split-Path -Parent $MyInvocation.MyCommand.Path }
    $repoRoot = Split-Path -Parent $scriptDir
    $ComposeFile = Join-Path $repoRoot 'docker\milvus-standalone.yml'
}

Write-Host '[Milvus] 正在停止容器...' -ForegroundColor Cyan
docker compose -f $ComposeFile down

if ($RemoveData) {
    Write-Host '[Milvus] 正在删除数据卷 kb_milvus_data ...' -ForegroundColor Yellow
    docker volume rm kb_milvus_data 2>$null | Out-Null
    Write-Host '[Milvus] 数据卷已删除（下次启动将是全新的空库）' -ForegroundColor Yellow
} else {
    Write-Host '[Milvus] 数据卷已保留，向量数据不会丢失' -ForegroundColor Green
}

Write-Host '[Milvus] 已停止 [OK]' -ForegroundColor Green
