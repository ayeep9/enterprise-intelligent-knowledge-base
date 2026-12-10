<#
.SYNOPSIS
    查看全栈容器日志。

.DESCRIPTION
    企业智能知识库系统 —— 阶段10 部署脚本。
    默认显示全部服务的最近 200 行；用 -Service 只看某一个服务，用 -Follow 持续跟随输出。

.PARAMETER Service
    服务名：mysql / redis / milvus / minio / backend / frontend；留空表示全部。

.PARAMETER Tail
    显示最近多少行，默认 200。

.PARAMETER Follow
    持续跟随输出（Ctrl+C 退出）。排查启动问题时最有用的模式。

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File scripts\deploy-logs.ps1

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File scripts\deploy-logs.ps1 -Service backend -Follow

.NOTES
    本文件必须以 UTF-8 **带 BOM** 保存（Windows PowerShell 5.1 会把无 BOM 的 UTF-8 当 GBK 解码）。
#>
[CmdletBinding()]
param(
    [ValidateSet('mysql', 'redis', 'milvus', 'minio', 'backend', 'frontend', '')]
    [string]$Service = '',
    [int]$Tail = 200,
    [switch]$Follow
)

$ErrorActionPreference = 'Stop'

$scriptDir = if ($PSScriptRoot) { $PSScriptRoot } else { Split-Path -Parent $MyInvocation.MyCommand.Path }
$repoRoot = Split-Path -Parent $scriptDir
$composeFile = Join-Path $repoRoot 'deploy\docker-compose.yml'
$envFile = Join-Path $repoRoot 'deploy\.env'

$args = @('-f', $composeFile)
if (Test-Path $envFile) { $args += @('--env-file', $envFile) }
$args += @('logs', '--tail', "$Tail")
if ($Follow) { $args += '--follow' }
if ($Service) { $args += $Service }

Write-Host "[日志] docker compose $($args -join ' ')" -ForegroundColor Cyan
& docker compose @args
