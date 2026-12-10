<#
.SYNOPSIS
    部署后全链路冒烟测试（前端 Nginx → 后端 → MySQL / Redis / Milvus / MinIO）。

.DESCRIPTION
    企业智能知识库系统 —— 阶段10 部署脚本。

    覆盖：前端可达 → 反向代理 → 登录 → 知识库 CRUD → 成员管理 → 文档上传/解析/向量化
          → 对话问答（含引用来源）→ 清理 → 限流 429 与 Retry-After。

    所有请求都走**前端 Nginx 的 /api 反代**（即浏览器实际走的路径），
    而不是直接打后端端口——这样一次验证同时覆盖了静态资源托管、反向代理与后端业务。

.PARAMETER FrontendPort
    前端端口，默认读取 deploy\.env 的 FRONTEND_PORT（缺省 8090）。

.PARAMETER SkipRateLimit
    跳过限流验证（该项会连续发 60+ 次请求，约 10-20 秒）。

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File scripts\deploy-smoke.ps1

.NOTES
    本文件必须以 UTF-8 **带 BOM** 保存（Windows PowerShell 5.1 会把无 BOM 的 UTF-8 当 GBK 解码）。
#>
[CmdletBinding()]
param(
    [int]$FrontendPort = 0,
    [switch]$SkipRateLimit
)

$ErrorActionPreference = 'Continue'

$scriptDir = if ($PSScriptRoot) { $PSScriptRoot } else { Split-Path -Parent $MyInvocation.MyCommand.Path }
$repoRoot = Split-Path -Parent $scriptDir
$envFile = Join-Path $repoRoot 'deploy\.env'
$workDir = Join-Path $env:TEMP 'kb-deploy-smoke'

if ($FrontendPort -eq 0) {
    $FrontendPort = 8090
    if (Test-Path $envFile) {
        foreach ($line in Get-Content $envFile) {
            if ($line -match '^\s*FRONTEND_PORT\s*=\s*(\d+)') { $FrontendPort = [int]$Matches[1] }
        }
    }
}
$base = "http://127.0.0.1:$FrontendPort"

if (-not (Test-Path $workDir)) { New-Item -ItemType Directory -Path $workDir -Force | Out-Null }
function Write-Body([string]$name, [string]$content) {
    $path = Join-Path $workDir $name
    [System.IO.File]::WriteAllText($path, $content, (New-Object System.Text.UTF8Encoding($false)))
    return $path
}

$loginBody = Write-Body 'login.json' '{"username":"admin","password":"123456"}'
$ragBody = Write-Body 'rag.json' '{"query":"年假有几天","kbIds":[1]}'
# ★ 名称带时间戳：kb_knowledge_base 上有 (owner_id, name) 唯一索引，而知识库是逻辑删除，
#   被删除的同名记录仍占用该唯一键——固定名称会导致第二次冒烟就撞唯一键（这是脚本幂等性要求，
#   同时也是产品侧的一个已知限制，见 docs/12 技术债）
$kbName = '冒烟测试知识库-' + (Get-Date -Format 'HHmmss')
$kbCreateBody = Write-Body 'kb-create.json' ("{""name"":""$kbName"",""description"":""deploy-smoke"",""visibility"":0}")
$kbUpdateBody = Write-Body 'kb-update.json' ("{""name"":""$kbName-已改名"",""visibility"":1}")
$memberBody = Write-Body 'member.json' '{"subjectType":"USER","subjectId":2,"perm":"READ"}'
$memberUpdBody = Write-Body 'member-upd.json' '{"subjectType":"USER","subjectId":2,"perm":"WRITE"}'
$docPath = Join-Path $workDir 'smoke.txt'
[System.IO.File]::WriteAllText($docPath,
    "# 冒烟测试文档`r`n`r`n第一条 年假需提前三个工作日在系统中提交申请，由部门负责人审批。`r`n`r`n第二条 病假需提供二级以上医院证明。`r`n",
    (New-Object System.Text.UTF8Encoding($false)))

$results = New-Object System.Collections.ArrayList
function Add-Result([string]$name, [bool]$ok, [string]$detail) {
    [void]$results.Add([pscustomobject]@{ 检查项 = $name; 结果 = $(if ($ok) { 'PASS' } else { 'FAIL' }); 说明 = $detail })
    $color = if ($ok) { 'Green' } else { 'Red' }
    Write-Host ("  [{0}] {1} - {2}" -f $(if ($ok) { 'OK' } else { '失败' }), $name, $detail) -ForegroundColor $color
}

Write-Host "==== 全链路冒烟测试 | 入口 $base ====" -ForegroundColor Cyan

# ---------- 1. 前端静态资源 ----------
try {
    $page = Invoke-WebRequest -Uri "$base/" -TimeoutSec 10 -UseBasicParsing
    $hasApp = $page.Content -match '/assets/index-'
    Add-Result '前端页面可达' ($page.StatusCode -eq 200) "HTTP $($page.StatusCode)"
    Add-Result '前端已构建产物' $hasApp 'index.html 引用了 hash 化的构建资源'
} catch {
    Add-Result '前端页面可达' $false $_.Exception.Message
    Write-Host '前端不可达，后续检查会连带失败；请先确认 deploy-up.ps1 已成功' -ForegroundColor Yellow
}

# ---------- 2. 经 Nginx 反代访问后端 ----------
$token = ''
try {
    $health = (& curl.exe -s "$base/api/health/ping") | ConvertFrom-Json
    Add-Result '反向代理 /api 可达' ($health.code -eq 0) "code=$($health.code) stage=$($health.data.stage)"
} catch {
    Add-Result '反向代理 /api 可达' $false $_.Exception.Message
}

# ---------- 3. 登录 ----------
try {
    $login = (& curl.exe -s -X POST "$base/api/auth/login" -H 'Content-Type: application/json' --data-binary "@$loginBody") | ConvertFrom-Json
    $token = $login.data.token
    Add-Result '登录（admin）' ($login.code -eq 0 -and $token.Length -gt 50) "权限码 $($login.data.user.permissions.Count) 项"
} catch {
    Add-Result '登录（admin）' $false $_.Exception.Message
}

if (-not $token) {
    Write-Host "`n登录失败，无法继续业务链路检查" -ForegroundColor Red
    $results | Format-Table -AutoSize
    exit 1
}
$auth = @('-H', "Authorization: Bearer $token")

# ---------- 4. 知识库 CRUD ----------
$kbId = 0
try {
    $created = (& curl.exe -s -X POST "$base/api/knowledge-bases" @auth -H 'Content-Type: application/json' --data-binary "@$kbCreateBody") | ConvertFrom-Json
    $kbId = $created.data.id
    Add-Result '创建知识库' ($created.code -eq 0) "id=$kbId 名称=$($created.data.name)"
} catch {
    Add-Result '创建知识库' $false $_.Exception.Message
}

if ($kbId -gt 0) {
    try {
        $updated = (& curl.exe -s -X PATCH "$base/api/knowledge-bases/$kbId" @auth -H 'Content-Type: application/json' --data-binary "@$kbUpdateBody") | ConvertFrom-Json
        Add-Result '修改知识库' ($updated.code -eq 0 -and $updated.data.visibility -eq 1) "名称=$($updated.data.name) 可见性=$($updated.data.visibility)"
    } catch {
        Add-Result '修改知识库' $false $_.Exception.Message
    }

    $memberId = 0
    try {
        $member = (& curl.exe -s -X POST "$base/api/knowledge-bases/$kbId/members" @auth -H 'Content-Type: application/json' --data-binary "@$memberBody") | ConvertFrom-Json
        $memberId = $member.data.id
        Add-Result '新增成员' ($member.code -eq 0) "memberId=$memberId 权限=$($member.data.perm)"
        $upd = (& curl.exe -s -X PATCH "$base/api/knowledge-bases/$kbId/members/$memberId" @auth -H 'Content-Type: application/json' --data-binary "@$memberUpdBody") | ConvertFrom-Json
        Add-Result '调整成员权限' ($upd.code -eq 0 -and $upd.data.perm -eq 'WRITE') "权限=$($upd.data.perm)"
    } catch {
        Add-Result '新增成员' $false $_.Exception.Message
    }
}

# ---------- 5. 文档上传 → 解析 → 向量化 ----------
$docId = 0
try {
    $up = (& curl.exe -s -X POST "$base/api/documents/upload/simple" @auth -F "kbId=$kbId" -F "file=@$docPath;type=text/plain") | ConvertFrom-Json
    $docId = $up.data.id
    Add-Result '上传文档（multipart）' ($up.code -eq 0 -and $docId -gt 0) "docId=$docId 大小=$($up.data.fileSize)B"
} catch {
    Add-Result '上传文档（multipart）' $false $_.Exception.Message
}

if ($docId -gt 0) {
    & curl.exe -s -X POST "$base/api/documents/$docId/parse" @auth | Out-Null
    $status = $null
    for ($i = 0; $i -lt 60; $i++) {
        Start-Sleep -Milliseconds 500
        $status = (& curl.exe -s "$base/api/documents/$docId/parse-status" @auth) | ConvertFrom-Json
        if ($status.data.status -eq 2 -or $status.data.status -eq 3) { break }
    }
    Add-Result '文档解析' ($status.data.status -eq 2) "状态=$($status.data.statusDesc) 切片=$($status.data.chunkCount)"

    try {
        $vec = (& curl.exe -s -X POST "$base/api/vector/documents/$docId/vectorize" @auth) | ConvertFrom-Json
        Add-Result '触发向量化' ($vec.code -eq 0) "受理=$($vec.data.accepted) provider=$($vec.data.provider)"
    } catch {
        Add-Result '触发向量化' $false $_.Exception.Message
    }
    Start-Sleep -Seconds 3
}

# ---------- 6. 对话问答（含引用来源）----------
# ★ 提问必须限定到刚创建的知识库：文档上传在新建库里，写死 kbIds=[1] 会查不到内容
$chatBody = Write-Body 'chat.json' ("{""query"":""年假需要提前多久申请"",""kbIds"":[$kbId]}")
try {
    $ask = (& curl.exe -s -X POST "$base/api/chat/ask" @auth -H 'Content-Type: application/json' --data-binary "@$chatBody") | ConvertFrom-Json
    $citationCount = @($ask.data.citations).Count
    Add-Result '对话问答' ($ask.code -eq 0 -and $ask.data.answer.Length -gt 0) "工具=$($ask.data.tools -join ',') 引用=$citationCount 轮数=$($ask.data.rounds)"
    Add-Result '回答带引用来源' ($citationCount -gt 0) "$(@($ask.data.citations | ForEach-Object { $_.docName }) -join ', ')"
} catch {
    Add-Result '对话问答' $false $_.Exception.Message
}

# ---------- 7. 清理 ----------
if ($docId -gt 0) {
    & curl.exe -s -X DELETE "$base/api/documents/$docId" @auth | Out-Null
    $gone = (& curl.exe -s "$base/api/documents/$docId" @auth) | ConvertFrom-Json
    Add-Result '删除文档' ($gone.code -ne 0) "删除后查询返回 code=$($gone.code)"
}
if ($kbId -gt 0) {
    $del = (& curl.exe -s -X DELETE "$base/api/knowledge-bases/$kbId" @auth) | ConvertFrom-Json
    Add-Result '删除知识库（级联）' ($del.code -eq 0) '文档/切片/向量/成员一并清理'
}

# ---------- 8. 限流 ----------
if (-not $SkipRateLimit) {
    $limited = $false
    $httpCode = '200'
    for ($i = 1; $i -le 65; $i++) {
        $httpCode = & curl.exe -s -o NUL -w '%{http_code}' -X POST "$base/api/rag/query" @auth -H 'Content-Type: application/json' --data-binary "@$ragBody"
        if ($httpCode -ne '200') { $limited = $true; break }
    }
    Add-Result '接口限流生效' $limited "第 $i 次请求 HTTP $httpCode"
    if ($limited) {
        $headers = & curl.exe -s -i -X POST "$base/api/rag/query" @auth -H 'Content-Type: application/json' --data-binary "@$ragBody"
        $hasRetryAfter = ($headers -join "`n") -match 'retry-after'
        $hasCode = ($headers -join "`n") -match '10006'
        Add-Result '限流响应契约' ($hasRetryAfter -and $hasCode) 'Retry-After 响应头 + code=10006 均可见'
    }
} else {
    Write-Host '  [跳过] 限流验证（-SkipRateLimit）' -ForegroundColor DarkGray
}

# ---------- 汇总 ----------
Write-Host ''
Write-Host '=============== 冒烟结果 ===============' -ForegroundColor Cyan
$results | Format-Table -AutoSize
$failed = @($results | Where-Object { $_.结果 -eq 'FAIL' }).Count
if ($failed -eq 0) {
    Write-Host "全部 $($results.Count) 项通过 [OK]" -ForegroundColor Green
    exit 0
}
Write-Host "$failed / $($results.Count) 项失败" -ForegroundColor Red
Write-Host '排查建议：scripts\deploy-logs.ps1 -Service backend -Follow' -ForegroundColor Yellow
exit 1
