<#
.SYNOPSIS
    开发环境一键自检：确认当前阶段开工所需的依赖服务与工作区状态。

.DESCRIPTION
    依次检查：
      1. 工具链版本（JDK / Maven / Node / npm）
      2. MySQL 端口、凭据可用性、kb_db 表数量
      3. MinIO 端口与健康检查（并提示存储桶）
      4. Redis / Docker 的当前状态（仅信息提示，阶段 8 起依赖 Redis）
      5. Git 分支、工作区是否干净、与远端是否同步

    检查项全部只读，不修改任何数据。凭据从 application-local.yml 读取，不会打印到屏幕。

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File scripts\check-env.ps1

.NOTES
    本文件必须以 UTF-8 **带 BOM** 保存：Windows PowerShell 5.1 会把无 BOM 的 UTF-8
    当作 GBK 解码，导致中文乱码并引发语法解析错误。
#>
[CmdletBinding()]
param(
    [string]$RepoRoot = ''
)

$ErrorActionPreference = 'Continue'

# Windows PowerShell 5.1 在 param() 默认值里取不到 $PSScriptRoot（会是空字符串），
# 因此改到脚本体内解析，并兼容 -File 与点源两种调用方式
if (-not $RepoRoot) {
    $scriptDir = if ($PSScriptRoot) { $PSScriptRoot } else { Split-Path -Parent $MyInvocation.MyCommand.Path }
    $RepoRoot = Split-Path -Parent $scriptDir
}

$script:failCount = 0
$script:warnCount = 0

function Write-Item {
    param(
        [string]$Status,
        [string]$Title,
        [string]$Detail = ''
    )
    switch ($Status) {
        'OK' { $color = 'Green'; $tag = '[ OK ]' }
        'WARN' { $color = 'Yellow'; $tag = '[WARN]'; $script:warnCount++ }
        'FAIL' { $color = 'Red'; $tag = '[FAIL]'; $script:failCount++ }
        default { $color = 'Gray'; $tag = '[INFO]' }
    }
    $line = '{0} {1}' -f $tag, $Title
    if ($Detail) { $line += "`n         $Detail" }
    Write-Host $line -ForegroundColor $color
}

function Test-PortListening {
    param([int]$Port)
    $conn = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue
    return [bool]$conn
}

function Get-YamlScalar {
    param([string]$Text, [string]$Key)
    $m = [regex]::Match($Text, "(?m)^\s*" + [regex]::Escape($Key) + "\s*:\s*(.+?)\s*$")
    if ($m.Success) { return $m.Groups[1].Value.Trim().Trim('"').Trim("'") }
    return $null
}

Write-Host ''
Write-Host '=============== 企业智能知识库系统 · 环境自检 ===============' -ForegroundColor Cyan
Write-Host ("仓库路径: {0}" -f $RepoRoot) -ForegroundColor Gray
Write-Host ''

# ---------------------------------------------------------------
# 1. 工具链
# ---------------------------------------------------------------
Write-Host '--- 1. 工具链 ---' -ForegroundColor Cyan

$java = (& java -version 2>&1 | Select-Object -First 1)
if ($java) { Write-Item OK 'JDK' $java } else { Write-Item FAIL 'JDK 未找到，需要 JDK 17+' }

$mvnLine = (& mvn -v 2>&1 | Select-Object -First 1)
if ($mvnLine -and $mvnLine -notmatch 'not recognized|不是内部') {
    Write-Item OK 'Maven' $mvnLine
} else {
    Write-Item FAIL 'Maven 未找到'
}

$nodeVersion = (& node -v 2>&1 | Select-Object -First 1)
if ($nodeVersion -match '^v') { Write-Item OK 'Node.js' $nodeVersion } else { Write-Item FAIL 'Node.js 未找到，需要 18+' }

$npmVersion = (& npm -v 2>&1 | Select-Object -First 1)
if ($npmVersion -match '^\d') { Write-Item OK 'npm' $npmVersion } else { Write-Item WARN 'npm 未找到（阶段 9 前端开发才需要）' }

# ---------------------------------------------------------------
# 2. 读取本地凭据
# ---------------------------------------------------------------
Write-Host ''
Write-Host '--- 2. 本地凭据 ---' -ForegroundColor Cyan

$localYml = Join-Path $RepoRoot 'backend\src\main\resources\application-local.yml'
$dbUser = $null
$dbPass = $null
if (Test-Path $localYml) {
    $ymlText = Get-Content $localYml -Raw -Encoding UTF8
    $dbUser = Get-YamlScalar $ymlText 'username'
    $dbPass = Get-YamlScalar $ymlText 'password'
    Write-Item OK 'application-local.yml 存在' ("路径: {0}" -f $localYml)
    if ($dbUser) {
        Write-Item OK '已解析到数据库账号' ("用户名: {0}（密码不显示）" -f $dbUser)
    } else {
        Write-Item WARN '未解析到数据库账号，请检查文件内容'
    }
} else {
    Write-Item FAIL 'application-local.yml 缺失' ('请复制 application-local.yml.example 并填写；缺失会导致应用启动失败')
}

# ---------------------------------------------------------------
# 3. MySQL
# ---------------------------------------------------------------
Write-Host ''
Write-Host '--- 3. MySQL ---' -ForegroundColor Cyan

if (Test-PortListening -Port 3306) {
    $svc = Get-Service -Name 'MYSQL' -ErrorAction SilentlyContinue
    if ($svc) {
        Write-Item OK 'MySQL 服务运行中' ("服务名: {0}，状态: {1}" -f $svc.Name, $svc.Status)
    } else {
        Write-Item OK '3306 端口已监听'
    }

    if ($dbUser -and $dbPass) {
        $mysqlCmd = Get-Command mysql -ErrorAction SilentlyContinue
        if ($mysqlCmd) {
            $sql = "select count(*) from information_schema.tables where table_schema='kb_db';"
            $rows = & mysql "-u$dbUser" "-p$dbPass" --connect-timeout=5 -N -B -e $sql 2>$null
            $tableCount = ($rows | Where-Object { $_ -match '^\d+$' } | Select-Object -First 1)
            if ($tableCount) {
                if ([int]$tableCount -ge 9) {
                    Write-Item OK 'kb_db 可连接' ("已建表 {0} 张（阶段 1-4 之后应不少于 9 张）" -f $tableCount)
                } else {
                    Write-Item WARN 'kb_db 表数量偏少' ("当前 {0} 张，应为 9 张；请依次执行 db\01-schema.sql、02-init-data.sql、03-document.sql" -f $tableCount)
                }
            } else {
                Write-Item FAIL 'kb_db 连接失败' '请确认库已创建、账号密码正确（见 application-local.yml）'
            }
        } else {
            Write-Item WARN '未找到 mysql 命令行客户端，跳过连通性检查'
        }
    } else {
        Write-Item WARN '缺少凭据，跳过连通性检查'
    }
} else {
    Write-Item FAIL 'MySQL 3306 未监听' '请执行: Start-Service MYSQL'
}

# ---------------------------------------------------------------
# 4. MinIO
# ---------------------------------------------------------------
Write-Host ''
Write-Host '--- 4. MinIO（阶段 3 起必备） ---' -ForegroundColor Cyan

$apiUp = Test-PortListening -Port 9000
$consoleUp = Test-PortListening -Port 9001
if (-not $apiUp) {
    Write-Item FAIL 'MinIO 9000 未监听' '请执行: powershell -ExecutionPolicy Bypass -File D:\MinIO\start-minio.ps1'
} else {
    $healthy = $false
    try {
        $resp = Invoke-WebRequest -Uri 'http://127.0.0.1:9000/minio/health/live' -TimeoutSec 5 -UseBasicParsing
        $healthy = ($resp.StatusCode -eq 200)
    } catch {
        $healthy = $false
    }
    if ($healthy) {
        $proc = Get-Process minio -ErrorAction SilentlyContinue | Select-Object -First 1
        $detail = 'API http://127.0.0.1:9000'
        if ($consoleUp) { $detail += '  控制台 http://127.0.0.1:9001' }
        if ($proc) { $detail += ("  PID={0}  内存={1}MB" -f $proc.Id, [math]::Round($proc.WorkingSet64 / 1MB, 1)) }
        Write-Item OK 'MinIO 健康检查通过' $detail
    } else {
        Write-Item FAIL 'MinIO 端口在监听但健康检查未通过' '查看日志: D:\MinIO\logs\minio.out.log 与 minio.err.log'
    }
}

# ---------------------------------------------------------------
# 5. Milvus（阶段5 起必备）与后续阶段依赖
# ---------------------------------------------------------------
Write-Host ''
Write-Host '--- 5. Milvus（阶段5 起必备）/ 后续依赖 ---' -ForegroundColor Cyan

$milvusUp = Test-PortListening -Port 19530
if (-not $milvusUp) {
    Write-Item FAIL 'Milvus 19530 未监听' '请执行: powershell -ExecutionPolicy Bypass -File scripts\start-milvus.ps1'
} else {
    $milvusHealthy = $false
    try {
        $resp = Invoke-WebRequest -Uri 'http://127.0.0.1:9091/healthz' -TimeoutSec 5 -UseBasicParsing
        $milvusHealthy = ($resp.StatusCode -eq 200)
    } catch {
        $milvusHealthy = $false
    }
    if ($milvusHealthy) {
        Write-Item OK 'Milvus 健康检查通过' 'gRPC 127.0.0.1:19530  健康检查 http://127.0.0.1:9091/healthz'
    } else {
        Write-Item FAIL 'Milvus 端口在监听但健康检查未通过' '查看日志: docker logs kb-milvus'
    }
}

$docker = Get-Command docker -ErrorAction SilentlyContinue
if ($docker) {
    $dockerServer = (& docker version --format '{{.Server.Version}}' 2>&1 | Select-Object -First 1)
    Write-Item INFO 'Docker 已安装' ("client/server: " + (& docker --version 2>&1 | Select-Object -First 1) + " / $dockerServer")
} else {
    Write-Item FAIL 'Docker 未安装' 'Milvus 依赖 Docker，请安装 Docker Desktop'
}

if (Test-PortListening -Port 6379) {
    # 阶段8 起 Redis 是会话/缓存/限流的必需品，因此不只检查端口，还实际 PING 一次并读版本
    $pong = $null
    $redisVersion = $null
    try {
        $redisCli = Get-Command redis-cli -ErrorAction SilentlyContinue
        if ($redisCli) {
            $pong = (& redis-cli -h 127.0.0.1 -p 6379 ping 2>$null)
            $redisVersion = (& redis-cli -h 127.0.0.1 -p 6379 info server 2>$null |
                Select-String 'redis_version' | Select-Object -First 1)
        } elseif ($docker) {
            $pong = (& docker exec kb-redis redis-cli ping 2>$null)
            $redisVersion = (& docker exec kb-redis redis-cli info server 2>$null |
                Select-String 'redis_version' | Select-Object -First 1)
        }
    } catch {
        # 忽略：下面按 pong 是否拿到 PONG 判定
    }

    if ($pong -and $pong.ToString().Trim() -eq 'PONG') {
        $versionText = if ($redisVersion) { ($redisVersion.ToString().Trim() -replace "`r", '') } else { '版本未知' }
        Write-Item OK 'Redis 可用（PING=PONG）' ("阶段8 会话/缓存/限流依赖；" + $versionText)
    } else {
        Write-Item WARN 'Redis 6379 在监听但 PING 未通过' '若为本机 Docker 容器：docker logs kb-redis'
    }
} else {
    Write-Item FAIL 'Redis 未运行' '阶段8 起必备，请执行: powershell -ExecutionPolicy Bypass -File scripts\start-redis.ps1'
}

# ---------------------------------------------------------------
# 6. Git
# ---------------------------------------------------------------
Write-Host ''
Write-Host '--- 6. Git 工作区 ---' -ForegroundColor Cyan

if (Test-Path (Join-Path $RepoRoot '.git')) {
    $branch = (git -C $RepoRoot rev-parse --abbrev-ref HEAD 2>$null)
    $dirty = (git -C $RepoRoot status --porcelain 2>$null)
    $lastCommit = (git -C $RepoRoot log -1 --format='%h %s' 2>$null)

    if ($dirty) {
        Write-Item WARN ("分支 {0} 有未提交改动" -f $branch) '阶段交付前请先提交并推送'
    } else {
        Write-Item OK ("分支 {0} 工作区干净" -f $branch)
    }
    Write-Item INFO '最新提交' $lastCommit

    $remote = (git -C $RepoRoot ls-remote --heads origin dev 2>$null)
    if ($remote) {
        $remoteHash = ($remote -split '\s+')[0]
        $localHash = (git -C $RepoRoot rev-parse HEAD 2>$null)
        if ($remoteHash -eq $localHash) {
            Write-Item OK '本地与远端 dev 一致' ("origin/dev = {0}" -f $remoteHash.Substring(0, 7))
        } else {
            Write-Item WARN '本地与远端 dev 不一致' '记得 git push origin dev'
        }
    } else {
        Write-Item WARN '无法读取远端（网络或凭据问题）'
    }
} else {
    Write-Item FAIL '当前目录不是 Git 仓库' $RepoRoot
}

# ---------------------------------------------------------------
# 汇总
# ---------------------------------------------------------------
Write-Host ''
Write-Host '=============== 自检结果 ===============' -ForegroundColor Cyan
if ($script:failCount -eq 0) {
    Write-Host ("通过（警告 {0} 项）—— 可以开始本阶段开发" -f $script:warnCount) -ForegroundColor Green
    Write-Host ''
    Write-Host '下一步：' -ForegroundColor Cyan
    Write-Host '  cd backend; mvn -B -ntp clean test      # 确认 274 个用例仍全绿'
    Write-Host '  cd backend; mvn spring-boot:run         # 启动后端 8080'
    Write-Host '  阶段说明与评审报告见 docs\09-阶段8-改动说明与评审报告.md'
} else {
    Write-Host ("存在 {0} 项阻塞问题，请先处理后再开工" -f $script:failCount) -ForegroundColor Red
}
Write-Host ''
exit $script:failCount
