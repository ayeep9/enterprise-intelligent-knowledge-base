# 【P2-06】排他锁压测执行器（本地环境专用）
#
# 职责：
#   1) 压测前用 PowerShell 执行 SHOW GLOBAL STATUS 采集 InnoDB 行锁指标，经环境变量注入压测脚本；
#   2) 执行 Node 压测脚本（SC1/SC2/SC3）；
#   3) 压测后用同样方式采集指标，计算增量并回写压测报告（AFTER 只有在压测结束后才能取到）；
#   4) 物理清理本次压测创建的文档与切片，确保不污染开发库；
#   5) 打印汇总（吞吐、延迟、失败率、业务码、行锁等待、死锁痕迹）。
#
# 用法：
#   pwsh -File scripts/stress/run-p2-06-stress.ps1 -Scenario all -Concurrency 16 -Rounds 3 -KbId 1
#
# 说明：本脚本只读/清理压测自身产生的数据；不改动任何业务代码与 SQL 锁语句。

param(
    [string]$Scenario = 'all',
    [int]$Concurrency = 16,
    [int]$Rounds = 3,
    [int]$KbId = 1,
    [string]$ReportPath = (Join-Path $env:TEMP 'kb-recon\p2-06-report.json')
)

$ErrorActionPreference = 'Continue'
$repoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$scriptPath = Join-Path $PSScriptRoot 'p2-06-lock-stress.mjs'

$dbUser = if ($env:KB_STRESS_DB_USER) { $env:KB_STRESS_DB_USER } else { 'kb' }
$dbName = if ($env:KB_STRESS_DB_NAME) { $env:KB_STRESS_DB_NAME } else { 'kb_db' }
$env:MYSQL_PWD = if ($env:KB_STRESS_DB_PASSWORD) { $env:KB_STRESS_DB_PASSWORD } else { '123456' }

function Get-InnodbLockMetrics {
    try {
        $rows = & mysql -h 127.0.0.1 -u $dbUser $dbName -N -e "SHOW GLOBAL STATUS LIKE 'Innodb%';" 2>$null
        if ($LASTEXITCODE -ne 0 -or -not $rows) { return $null }
        $map = @{}
        foreach ($row in $rows) {
            $parts = $row -split "`t"
            if ($parts.Count -ge 2 -and $parts[0] -match 'deadlock|row_lock') {
                $map[$parts[0]] = [double]$parts[1]
            }
        }
        return $map
    } catch {
        Write-Warning "行锁指标采集失败（仅告警，不中断压测）：$($_.Exception.Message)"
        return $null
    }
}

function Invoke-SqlCleanup([string]$Statement) {
    try { & mysql -h 127.0.0.1 -u $dbUser $dbName -N -e $Statement 2>$null } catch { }
}

Write-Host "===== 【P2-06】排他锁压测 | 场景=$Scenario 并发=$Concurrency 轮次=$Rounds 知识库=$KbId ====="
$lockBefore = Get-InnodbLockMetrics
if ($lockBefore) {
    $env:KB_STRESS_LOCK_BEFORE = ($lockBefore | ConvertTo-Json -Compress)
    Write-Host "行锁指标（压测前）：$(($lockBefore | ConvertTo-Json -Compress))"
} else {
    Write-Warning "未取到压测前的行锁指标，报告将缺少该维度"
}

$env:KB_STRESS_KB_ID = "$KbId"
$env:KB_STRESS_REPORT = $ReportPath
if (-not $env:KB_STRESS_APP_LOG) {
    $env:KB_STRESS_APP_LOG = Join-Path $env:TEMP 'kb-dev\backend.out.log'
}

node $scriptPath $Scenario $Concurrency $Rounds $KbId
$nodeExit = $LASTEXITCODE

$lockAfter = Get-InnodbLockMetrics
$report = $null
if (Test-Path $ReportPath) {
    $report = Get-Content $ReportPath -Raw | ConvertFrom-Json
    if ($lockBefore -and $lockAfter) {
        $delta = @{}
        foreach ($key in $lockAfter.Keys) {
            $delta[$key] = [double]$lockAfter[$key] - [double]($lockBefore[$key])
        }
        if ($report.PSObject.Properties.Name -contains 'lockMetrics') {
            $report.lockMetrics.before = $lockBefore
            $report.lockMetrics.after = $lockAfter
            $report.lockMetrics.delta = $delta
        } else {
            $report | Add-Member -NotePropertyName lockMetrics -NotePropertyValue ([pscustomobject]@{
                before = $lockBefore; after = $lockAfter; delta = $delta
            })
        }
        Write-Host "行锁指标增量：$($delta | ConvertTo-Json -Compress)"
    }
    # 逐轮明细（吞吐/延迟/失败率/业务码）已由 Node 脚本输出；此处只补行锁与死锁维度
    if ($report.appLog -and $report.appLog.before -ge 0) {
        Write-Host "  后端日志死锁痕迹：$($report.appLog.before) → $($report.appLog.after)（增量 $($report.appLog.after - $report.appLog.before)）"
    }
    $report | ConvertTo-Json -Depth 12 | Set-Content -Path $ReportPath -Encoding UTF8
}

# 物理清理：接口已做逻辑删除（并触发向量清理），这里把残留行物理移除
if ($report -and $report.createdDocIds) {
    $ids = @($report.createdDocIds | Where-Object { $_ -match '^\d+$' })
    if ($ids.Count -gt 0) {
        $list = ($ids | ForEach-Object { "'$_'" }) -join ','
        Invoke-SqlCleanup "DELETE FROM kb_chunk WHERE doc_id IN ($list);"
        Invoke-SqlCleanup "DELETE FROM kb_document WHERE id IN ($list);"
        Write-Host "物理清理完成：文档 $($ids.Count) 篇（含切片）"
    }
}
$leftover = (& mysql -h 127.0.0.1 -u $dbUser $dbName -N -e "SELECT COUNT(1) FROM kb_document WHERE file_name LIKE 'STRESS-P2-06%' OR file_name = 'same-name.txt';" 2>$null)
Write-Host "残留压测文档（应为 0）：$leftover"
Write-Host "报告路径：$ReportPath"
exit $nodeExit
