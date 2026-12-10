<#
.SYNOPSIS
    停止全栈容器。

.DESCRIPTION
    企业智能知识库系统 —— 阶段10 部署脚本。
    默认只停止并删除容器，**保留数据卷**（数据库、会话、向量、对象存储的数据都还在），
    下次 deploy-up.ps1 即可恢复原状。加 -RemoveData 才会连数据卷一起删除。

.PARAMETER RemoveData
    同时删除数据卷（kb-mysql-data / kb-redis-stack-data / kb-milvus-stack-data / kb-minio-data）。
    ★ 这会清空全部文档、切片、向量、会话与账号数据，不可恢复。

.PARAMETER PurgeVolume
    【E-05】与 -RemoveData 等价（保留旧参数名以兼容既有脚本），删除全部数据卷。

.PARAMETER EnvFile
    环境变量文件，默认 deploy\.env。

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File scripts\deploy-down.ps1

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File scripts\deploy-down.ps1 -RemoveData

.NOTES
    本文件必须以 UTF-8 **带 BOM** 保存（Windows PowerShell 5.1 会把无 BOM 的 UTF-8 当 GBK 解码）。
#>
[CmdletBinding()]
param(
    [switch]$RemoveData,
    [switch]$PurgeVolume,
    [string]$EnvFile = ''
)

$ErrorActionPreference = 'Stop'

$scriptDir = if ($PSScriptRoot) { $PSScriptRoot } else { Split-Path -Parent $MyInvocation.MyCommand.Path }
$repoRoot = Split-Path -Parent $scriptDir
$composeFile = Join-Path $repoRoot 'deploy\docker-compose.yml'
if (-not $EnvFile) { $EnvFile = Join-Path $repoRoot 'deploy\.env' }

if (-not (Get-Command docker -ErrorAction SilentlyContinue)) {
    throw '未找到 docker 命令'
}
if (-not (Test-Path $composeFile)) {
    throw "未找到编排文件：$composeFile"
}

if ($PurgeVolume) { $RemoveData = $true }
if ($RemoveData -and -not $PurgeVolume) {
    $answer = Read-Host '将删除全部数据卷（文档/切片/向量/会话/账号），确认请输入 yes'
    if ($answer -ne 'yes') {
        Write-Host '已取消' -ForegroundColor Yellow
        exit 0
    }
}

$args = @('-f', $composeFile)
if (Test-Path $EnvFile) { $args += @('--env-file', $EnvFile) }
$args += @('down', '--remove-orphans')
if ($RemoveData) { $args += @('--volumes') }

Write-Host "[停机] docker compose $($args -join ' ')" -ForegroundColor Cyan
& docker compose @args
if ($LASTEXITCODE -ne 0) {
    throw 'docker compose down 失败'
}

if ($RemoveData) {
    Write-Host '[停机] 已停止并删除数据卷（全部数据清空）' -ForegroundColor Yellow
} else {
    Write-Host '[停机] 已停止，数据卷保留；下次 deploy-up.ps1 可直接恢复' -ForegroundColor Green
}
