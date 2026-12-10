#Requires -Version 7.0
# ===================================================================
# 【P3-13】停止"独立隔离 Docker 环境"（rag-dev-* 实例）
#
# 安全边界（默认最保守）：
#   - 只停止并移除 rag-dev- 前缀、且属于 compose project rag-dev-isolated 的容器；
#   - 默认**保留**数据卷（rag-dev-*-data），下次 start 可续用；
#   - 默认**保留**网络 rag-dev-net（外部网络，由 start-isolated.ps1 负责创建）；
#   - 绝不触碰 kb-*（本项目共享实例）、rag-*（姊妹 Agent 项目）等任何其它容器/卷/网络。
#
# 幂等：环境中本来就没有容器时，直接打印"无需停止"并 exit 0。
#
# 用法：
#   pwsh -File scripts/dev/stop-isolated.ps1                  # 只停容器，保留数据卷与网络
#   pwsh -File scripts/dev/stop-isolated.ps1 -RemoveVolumes   # 连数据卷一起删（数据不可恢复）
#   pwsh -File scripts/dev/stop-isolated.ps1 -RemoveNetwork   # 容器与卷都清掉后，再删 rag-dev-net
# ===================================================================
[CmdletBinding()]
param(
    # 同时删除 rag-dev-*-data 数据卷（**不可恢复**，会清空隔离库全部数据）
    [switch]$RemoveVolumes,
    # 删除 rag-dev-net 网络（要求本环境容器已全部移除）
    [switch]$RemoveNetwork,
    # 跳过交互确认（CI / 自动化场景）
    [switch]$Force
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

$RepoRoot    = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$ComposeDir  = Join-Path $RepoRoot 'docker\isolated'
$ComposeFile = Join-Path $ComposeDir 'docker-compose.yml'
$EnvFile     = Join-Path $ComposeDir '.env'
$ProjectName = 'rag-dev-isolated'
$NetworkName = 'rag-dev-net'
$VolumeNames = @('rag-dev-mysql-data', 'rag-dev-redis-data', 'rag-dev-milvus-data', 'rag-dev-minio-data')

function Write-Step([string]$Text) { Write-Host "==> $Text" -ForegroundColor Cyan }
function Write-Ok([string]$Text)   { Write-Host "  [OK]   $Text" -ForegroundColor Green }
function Write-Warn2([string]$Text){ Write-Host "  [WARN] $Text" -ForegroundColor Yellow }
function Stop-Check([string]$Text) {
    Write-Host "  [STOP] $Text" -ForegroundColor Red
    Write-Host "  已按约束中止：不做任何删除动作。" -ForegroundColor Red
    exit 1
}

docker version --format '{{.Server.Version}}' 2>$null | Out-Null
if ($LASTEXITCODE -ne 0) { Stop-Check '无法连接 docker 守护进程，请先启动 Docker Desktop。' }

# ---------------------------------------------------------------- 1. 盘点（只读）
Write-Step '1/5 盘点本隔离环境资源'
$ours = @()
$rows = docker ps -a --filter "label=com.docker.compose.project=$ProjectName" --format '{{.Names}}|{{.Status}}|{{.Label "com.docker.compose.project"}}' 2>$null
foreach ($row in $rows) {
    $parts = $row.Split('|')
    if ($parts.Count -lt 1 -or [string]::IsNullOrWhiteSpace($parts[0])) { continue }
    # 双重校验：名字前缀 + project 标签，两个条件都满足才纳入清理范围
    if (-not $parts[0].StartsWith('rag-dev-')) {
        Write-Warn2 "容器 $($parts[0]) 带 $ProjectName 标签但名字不是 rag-dev- 前缀，已跳过（不清理）。"
        continue
    }
    $ours += $parts[0]
}

if ($ours.Count -eq 0) {
    Write-Ok '没有属于本隔离环境的容器（无需停止）'
} else {
    Write-Ok ("待停止容器 {0} 个：{1}" -f $ours.Count, ($ours -join ', '))
}

$existingVolumes = @()
foreach ($vol in $VolumeNames) {
    $found = docker volume ls --filter "name=^${vol}$" --format '{{.Name}}' 2>$null
    if (-not [string]::IsNullOrWhiteSpace($found)) {
        $owner = docker volume inspect $vol --format '{{index .Labels "com.docker.compose.project"}}' 2>$null
        if ($owner -ne $ProjectName) {
            Write-Warn2 "卷 $vol 存在但属于 project '$owner'，不属于本隔离环境，已跳过（不删除）。"
            continue
        }
        $existingVolumes += $vol
    }
}
$networkExists = -not [string]::IsNullOrWhiteSpace((docker network ls --filter "name=^${NetworkName}$" --format '{{.Name}}' 2>$null))

# ---------------------------------------------------------------- 2. 确认
Write-Step '2/5 停止计划确认'
Write-Host ('    容器：{0}' -f $(if ($ours.Count -eq 0) { '无' } else { $ours -join ', ' }))
Write-Host ('    数据卷：{0}' -f $(if ($RemoveVolumes) { "删除 $(if ($existingVolumes.Count -eq 0) { '无' } else { $existingVolumes -join ', ' })" } else { "保留 $(if ($existingVolumes.Count -eq 0) { '无' } else { $existingVolumes -join ', ' })" }))
Write-Host ('    网络：{0}' -f $(if ($RemoveNetwork) { "删除 $NetworkName" } else { "保留 $NetworkName" }))
if (-not $Force -and ($ours.Count -gt 0 -or ($RemoveVolumes -and $existingVolumes.Count -gt 0) -or $RemoveNetwork)) {
    $answer = Read-Host '    确认执行？(y/N)'
    if ($answer -notin @('y', 'Y', 'yes', 'YES')) { Write-Host '已取消。'; exit 0 }
}

# ---------------------------------------------------------------- 3. 停止并移除容器
Write-Step '3/5 停止并移除容器（仅 rag-dev-*）'
if ($ours.Count -eq 0) {
    Write-Ok '跳过：无容器'
} elseif (Test-Path $ComposeFile) {
    # 用 compose down 保证"网络/卷不删"的行为与编排文件一致；-v 由本脚本显式控制
    $downArgs = @('compose', '-f', $ComposeFile, 'down', '--remove-orphans')
    if (Test-Path $EnvFile) { $downArgs = @('compose', '-f', $ComposeFile, '--env-file', $EnvFile, 'down', '--remove-orphans') }
    if ($RemoveVolumes) { $downArgs += '-v' }
    & docker @downArgs
    if ($LASTEXITCODE -ne 0) { Stop-Check "docker compose down 失败（exit $LASTEXITCODE）。" }
    Write-Ok 'compose down 完成'
} else {
    # 编排文件缺失时的兜底：逐个 stop + rm（仍然只针对已双重校验过的 rag-dev-* 容器）
    foreach ($name in $ours) {
        docker stop $name 2>$null | Out-Null
        docker rm $name 2>$null | Out-Null
        Write-Ok "已移除 $name"
    }
}

# ---------------------------------------------------------------- 4. 复核容器是否清空
Write-Step '4/5 复核'
$left = @()
foreach ($name in @('rag-dev-mysql', 'rag-dev-redis', 'rag-dev-milvus', 'rag-dev-minio', 'rag-dev-backend')) {
    $found = docker ps -a --filter "name=^${name}$" --format '{{.Names}}' 2>$null
    if (-not [string]::IsNullOrWhiteSpace($found)) { $left += $name }
}
if ($left.Count -gt 0) {
    Write-Warn2 ("仍有容器存在：{0}（compose down 可能被外部依赖阻塞）" -f ($left -join ', '))
    docker compose -f $ComposeFile ps 2>$null
} else {
    Write-Ok '本隔离环境容器已全部移除'
}

# ---------------------------------------------------------------- 5. 可选：删网络
Write-Step '5/5 网络处理'
if ($RemoveNetwork) {
    if (-not $networkExists) {
        Write-Ok "网络 $NetworkName 不存在（无需删除）"
    } else {
        $leftContainers = docker network inspect $NetworkName --format '{{len .Containers}}' 2>$null
        if ($leftContainers -and [int]$leftContainers -gt 0) {
            Stop-Check "网络 $NetworkName 上仍挂着 $leftContainers 个容器，拒绝删除。"
        }
        docker network rm $NetworkName 2>$null | Out-Null
        if ($LASTEXITCODE -ne 0) { Stop-Check "删除网络 $NetworkName 失败。" }
        Write-Ok "已删除网络 $NetworkName"
    }
} else {
    Write-Ok "保留网络 $NetworkName（下次 start 直接复用）"
}

# ---------------------------------------------------------------- 收尾：旧环境未受影响
Write-Host ''
Write-Host '================ 停止完成 ================' -ForegroundColor Green
$shared = docker ps --format '{{.Names}}' 2>$null | Where-Object { -not $_.StartsWith('rag-dev-') }
if ($shared.Count -gt 0) {
    Write-Host '  其它项目/共享实例仍在运行（未被本脚本改动）：'
    $shared | ForEach-Object { Write-Host "    $_" }
} else {
    Write-Host '  当前没有其它容器在运行。'
}
Write-Host "  数据卷：$(if ($RemoveVolumes) { '已删除' } else { '已保留，可下次 start 续用' })"
Write-Host '==========================================' -ForegroundColor Green
