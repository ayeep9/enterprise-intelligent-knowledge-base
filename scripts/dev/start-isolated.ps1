#Requires -Version 7.0
# ===================================================================
# 【P3-13】一键拉起"独立隔离 Docker 环境"（rag-dev-* 实例）
#
# 与旧环境的边界（脚本只增不改）：
#   - 只创建/启动 rag-dev- 前缀的容器、rag-dev- 前缀的命名卷、rag-dev-net 网络；
#   - 不会 stop/rm/delete 任何 kb-*（本项目的共享实例）或 rag-*（姊妹 Agent 项目）资源；
#   - 端口全部与旧环境错开（见 docker/isolated/.env.example 的端口注释）。
#
# 幂等：重复执行不会报错——已存在的网络/卷/容器会被复用，compose 只做增量收敛。
#
# 执行前置自检（不通过则**停止并上报**，绝不强行覆盖）：
#   1. docker 守护进程可用；
#   2. 同名容器若已存在，必须属于 compose project rag-dev-isolated（否则是别的项目占名）；
#   3. 同名数据卷若已存在，必须带 rag-dev-isolated 的 compose 标签（否则是别人的数据）；
#   4. 计划使用的宿主机端口若被占用，占用者必须是"本隔离环境自己的容器"。
#
# 用法：
#   pwsh -File scripts/dev/start-isolated.ps1                 # 完整拉起（含后端 jar 打包）
#   pwsh -File scripts/dev/start-isolated.ps1 -NoBuild        # 跳过 mvn 打包（jar 已存在时更快）
#   pwsh -File scripts/dev/start-isolated.ps1 -OnlyInfra      # 只起 4 个中间件，不起后端
# ===================================================================
[CmdletBinding()]
param(
    # 跳过 Maven 打包（backend/target 下已有 jar 时使用）
    [switch]$NoBuild,
    # 只拉起中间件（MySQL/Redis/Milvus/MinIO），不构建/启动后端容器
    [switch]$OnlyInfra,
    # 健康等待上限（秒）
    [int]$TimeoutSec = 420
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

# ---------------------------------------------------------------- 常量与路径
$RepoRoot    = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$ComposeDir  = Join-Path $RepoRoot 'docker\isolated'
$ComposeFile = Join-Path $ComposeDir 'docker-compose.yml'
$EnvFile     = Join-Path $ComposeDir '.env'
$EnvExample  = Join-Path $ComposeDir '.env.example'
$ProjectName = 'rag-dev-isolated'
$NetworkName = 'rag-dev-net'
$ContainerNames = @('rag-dev-mysql', 'rag-dev-redis', 'rag-dev-milvus', 'rag-dev-minio', 'rag-dev-backend')
$VolumeNames    = @('rag-dev-mysql-data', 'rag-dev-redis-data', 'rag-dev-milvus-data', 'rag-dev-minio-data')

function Write-Step([string]$Text) { Write-Host "==> $Text" -ForegroundColor Cyan }
function Write-Ok([string]$Text)   { Write-Host "  [OK]   $Text" -ForegroundColor Green }
function Write-Warn2([string]$Text){ Write-Host "  [WARN] $Text" -ForegroundColor Yellow }
function Stop-Check([string]$Text) {
    Write-Host "  [STOP] $Text" -ForegroundColor Red
    Write-Host "  已按约束中止：不强行覆盖、不删除任何既有资源。请人工确认后重试。" -ForegroundColor Red
    exit 1
}

# ---------------------------------------------------------------- 1. 依赖自检
Write-Step '1/8 环境自检（docker / compose）'
try {
    $dockerVersion = (docker version --format '{{.Server.Version}}' 2>$null | Select-Object -First 1)
} catch {
    Stop-Check '无法连接 docker 守护进程，请先启动 Docker Desktop。'
}
if ([string]::IsNullOrWhiteSpace($dockerVersion)) {
    Stop-Check '无法连接 docker 守护进程（docker version 无输出），请先启动 Docker Desktop。'
}
docker compose version --short 2>$null | Out-Null
if ($LASTEXITCODE -ne 0) { Stop-Check 'docker compose 不可用（需要 Compose V2）。' }
Write-Ok "docker $dockerVersion / compose 可用"

# ---------------------------------------------------------------- 2. .env 自检
Write-Step '2/8 环境变量文件自检'
if (-not (Test-Path $EnvFile)) {
    Copy-Item $EnvExample $EnvFile
    Write-Ok "已从模板生成 $EnvFile（如需改端口/密码请编辑该文件）"
} else {
    Write-Ok ".env 已存在：$EnvFile"
}

# 读取 .env（仅用于端口自检与结果展示；compose 自己也会读）
$envMap = @{}
foreach ($line in Get-Content $EnvFile) {
    $trimmed = $line.Trim()
    if ($trimmed -eq '' -or $trimmed.StartsWith('#')) { continue }
    $idx = $trimmed.IndexOf('=')
    if ($idx -gt 0) {
        $envMap[$trimmed.Substring(0, $idx).Trim()] = $trimmed.Substring($idx + 1).Trim()
    }
}
function Get-EnvValue([string]$Key, [string]$Default) {
    if ($envMap.ContainsKey($Key) -and -not [string]::IsNullOrWhiteSpace($envMap[$Key])) { return $envMap[$Key] }
    return $Default
}

$plannedPorts = [ordered]@{
    'MySQL'          = [int](Get-EnvValue 'RAG_DEV_MYSQL_PORT' '13307')
    'Redis'          = [int](Get-EnvValue 'RAG_DEV_REDIS_PORT' '16380')
    'Milvus gRPC'    = [int](Get-EnvValue 'RAG_DEV_MILVUS_PORT' '19532')
    'Milvus metrics' = [int](Get-EnvValue 'RAG_DEV_MILVUS_METRICS_PORT' '19093')
    'MinIO API'      = [int](Get-EnvValue 'RAG_DEV_MINIO_PORT' '19002')
    'MinIO Console'  = [int](Get-EnvValue 'RAG_DEV_MINIO_CONSOLE_PORT' '19003')
    'Backend'        = [int](Get-EnvValue 'RAG_DEV_BACKEND_PORT' '18080')
}

# ---------------------------------------------------------------- 3. 容器冲突自检
Write-Step '3/8 同名容器冲突自检'
foreach ($name in $ContainerNames) {
    $existing = docker ps -a --filter "name=^${name}$" --format '{{.Names}}' 2>$null
    if ([string]::IsNullOrWhiteSpace($existing)) { continue }
    $owner = docker inspect $name --format '{{index .Config.Labels "com.docker.compose.project"}}' 2>$null
    if ($owner -ne $ProjectName) {
        Stop-Check "容器 $name 已存在但属于 project '$owner'（不是 $ProjectName），拒绝覆盖。"
    }
    Write-Ok "容器 $name 已属于本隔离环境，将复用"
}
if ($ContainerNames.Count -gt 0) { Write-Ok '无跨项目同名容器' }

# ---------------------------------------------------------------- 4. 数据卷冲突自检
Write-Step '4/8 同名数据卷冲突自检'
foreach ($vol in $VolumeNames) {
    $existing = docker volume ls --filter "name=^${vol}$" --format '{{.Name}}' 2>$null
    if ([string]::IsNullOrWhiteSpace($existing)) { continue }
    $owner = docker volume inspect $vol --format '{{index .Labels "com.docker.compose.project"}}' 2>$null
    if ($owner -ne $ProjectName) {
        Stop-Check "数据卷 $vol 已存在但标签为 project='$owner'（不是 $ProjectName），可能存放别人的数据，拒绝复用。"
    }
    Write-Ok "数据卷 $vol 已属于本隔离环境，将复用"
}
Write-Ok '无跨项目同名数据卷'

# ---------------------------------------------------------------- 5. 端口冲突自检
Write-Step '5/8 宿主机端口冲突自检'
$ourPublishing = @()
$psRows = docker ps --format '{{.Names}}|{{.Ports}}' 2>$null
foreach ($row in $psRows) {
    $parts = $row.Split('|')
    if ($parts.Count -lt 2) { continue }
    if (-not $parts[0].StartsWith('rag-dev-')) { continue }
    $ourPublishing += $parts[1]
}
$ourPortsText = ($ourPublishing -join ' ')
foreach ($kv in $plannedPorts.GetEnumerator()) {
    $label = $kv.Key
    $port  = $kv.Value
    $conn  = Get-NetTCPConnection -State Listen -LocalPort $port -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($null -eq $conn) {
        Write-Ok ("{0,-15} 端口 {1} 空闲" -f $label, $port)
        continue
    }
    # 已监听：只有"本隔离环境自己的容器"占用才允许继续（幂等重跑）
    if ($ourPortsText -match ":$port->") {
        Write-Ok ("{0,-15} 端口 {1} 已由本隔离环境容器占用（幂等复用）" -f $label, $port)
        continue
    }
    $procName = (Get-Process -Id $conn.OwningProcess -ErrorAction SilentlyContinue).ProcessName
    Stop-Check ("{0} 端口 {1} 已被进程 '{2}'(PID {3}) 占用，且不属于本隔离环境；请改 .env 里的端口或先释放该端口。" -f $label, $port, $procName, $conn.OwningProcess)
}

# ---------------------------------------------------------------- 6. 网络
Write-Step "6/8 网络 $NetworkName"
$netExists = docker network ls --filter "name=^${NetworkName}$" --format '{{.Name}}' 2>$null
if ([string]::IsNullOrWhiteSpace($netExists)) {
    docker network create --driver bridge --label project=kb-rag --label env=isolated $NetworkName | Out-Null
    if ($LASTEXITCODE -ne 0) { Stop-Check "创建网络 $NetworkName 失败。" }
    Write-Ok "已创建 bridge 网络 $NetworkName"
} else {
    $driver = docker network inspect $NetworkName --format '{{.Driver}}' 2>$null
    if ($driver -ne 'bridge') { Stop-Check "网络 $NetworkName 已存在但驱动为 '$driver'（期望 bridge）。" }
    Write-Ok "网络 $NetworkName 已存在（driver=bridge），复用"
}

# ---------------------------------------------------------------- 7. 构建后端 jar（可选）
$composeServices = @('mysql', 'redis', 'milvus', 'minio')
if (-not $OnlyInfra) {
    $composeServices += 'backend'
    Write-Step '7/8 后端 jar 与镜像构建'
    $jar = Get-ChildItem (Join-Path $RepoRoot 'backend\target') -Filter 'kb-backend-*.jar' -ErrorAction SilentlyContinue |
           Where-Object { $_.Name -notlike '*sources*' -and $_.Name -notlike '*javadoc*' -and $_.Name -notlike '*.original' } |
           Sort-Object LastWriteTime -Descending | Select-Object -First 1
    if ($NoBuild -and $null -eq $jar) {
        Stop-Check '指定了 -NoBuild，但 backend/target 下没有 kb-backend-*.jar，请先执行 mvn -o -DskipTests package。'
    }
    if ($null -eq $jar -or -not $NoBuild) {
        Write-Host '    执行 mvn -o -DskipTests package（离线模式，首次约 1-2 分钟）...'
        $mvn = Get-Command mvn -ErrorAction SilentlyContinue
        if ($null -eq $mvn) {
            $candidate = 'D:\maven\apache-maven-3.9.12-bin\apache-maven-3.9.12\bin\mvn.cmd'
            if (-not (Test-Path $candidate)) { Stop-Check '未找到 mvn 可执行文件，请安装 Maven 或改用 -NoBuild 配合已打包的 jar。' }
            $mvnPath = $candidate
        } else {
            $mvnPath = $mvn.Source
        }
        Push-Location (Join-Path $RepoRoot 'backend')
        try {
            & $mvnPath -o -q -DskipTests package
            if ($LASTEXITCODE -ne 0) { Stop-Check 'mvn package 失败（exit '"$LASTEXITCODE"'），请先修复编译问题。' }
        } finally {
            Pop-Location
        }
        $jar = Get-ChildItem (Join-Path $RepoRoot 'backend\target') -Filter 'kb-backend-*.jar' |
               Where-Object { $_.Name -notlike '*sources*' -and $_.Name -notlike '*javadoc*' -and $_.Name -notlike '*.original' } |
               Sort-Object LastWriteTime -Descending | Select-Object -First 1
        if ($null -eq $jar) { Stop-Check 'mvn package 完成但未找到 kb-backend-*.jar。' }
        Write-Ok ("jar: {0} ({1:N1} MB)" -f $jar.Name, ($jar.Length / 1MB))
    } else {
        Write-Ok ("复用已有 jar: {0} ({1:N1} MB)" -f $jar.Name, ($jar.Length / 1MB))
    }
}

# ---------------------------------------------------------------- 8. compose up + 健康等待
Write-Step '8/8 compose 拉起并等待健康'
Push-Location $RepoRoot
try {
    # --build：后端镜像是本地构建产物（rag-dev-backend:1.0.0），
    # 不加该参数 compose 会先尝试从远端仓库 pull，导致卡住或失败。
    $upArgs = @('compose', '-f', $ComposeFile, '--env-file', $EnvFile, 'up', '-d', '--build', '--wait', '--wait-timeout', "$TimeoutSec")
    if ($OnlyInfra) {
        # 只起中间件：显式列出服务名，避免 compose 顺带构建 backend
        $upArgs = @('compose', '-f', $ComposeFile, '--env-file', $EnvFile, 'up', '-d', '--wait', '--wait-timeout', "$TimeoutSec") + $composeServices
    }
    & docker @upArgs
    if ($LASTEXITCODE -ne 0) {
        Write-Warn2 "compose up 未在 ${TimeoutSec}s 内全部健康（exit $LASTEXITCODE），输出各容器状态供排查："
        docker compose -f $ComposeFile --env-file $EnvFile ps
        Stop-Check '隔离环境未能全部健康启动，未做任何删除操作；请查看上面的容器状态与 docker compose logs。'
    }
} finally {
    Pop-Location
}
Write-Ok '全部服务健康'

# ---------------------------------------------------------------- 结果汇总
Write-Host ''
Write-Host '================ 隔离环境已就绪（rag-dev-*）================' -ForegroundColor Green
docker ps --filter "name=rag-dev-" --format '{{.Names}}\t{{.Status}}\t{{.Ports}}' | ForEach-Object { Write-Host "  $_" }
Write-Host ''
Write-Host '  端点（宿主机，全部绑 127.0.0.1）：'
Write-Host ("   MySQL        : 127.0.0.1:{0}   (db={1}, user={2})" -f $plannedPorts['MySQL'], (Get-EnvValue 'RAG_DEV_DB_NAME' 'kb_db'), (Get-EnvValue 'RAG_DEV_DB_USERNAME' 'ragdev'))
Write-Host ("   Redis        : 127.0.0.1:{0}" -f $plannedPorts['Redis'])
Write-Host ("   Milvus       : 127.0.0.1:{0}   (metrics {1})" -f $plannedPorts['Milvus gRPC'], $plannedPorts['Milvus metrics'])
Write-Host ("   MinIO        : http://127.0.0.1:{0}   (console http://127.0.0.1:{1})" -f $plannedPorts['MinIO API'], $plannedPorts['MinIO Console'])
if (-not $OnlyInfra) {
    Write-Host ("   Backend      : http://127.0.0.1:{0}   (Swagger /swagger-ui.html, 探活 /api/health/ping)" -f $plannedPorts['Backend'])
}
Write-Host ''
Write-Host '  停止：pwsh -File scripts/dev/stop-isolated.ps1'
Write-Host '  日志：docker compose -f docker/isolated/docker-compose.yml --env-file docker/isolated/.env logs -f [服务名]'
Write-Host '============================================================' -ForegroundColor Green
