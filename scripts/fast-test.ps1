# 【E-04】日常开发门禁：只跑 @Tag("unit")，产出 target/site/jacoco-unit 报告。
$ErrorActionPreference = 'Stop'
Push-Location (Join-Path $PSScriptRoot '..')
try {
    Write-Host '[fast-test] 只执行 unit 层（integration 已排除）...'
    & mvn -o -q -f backend/pom.xml verify -Pfast-test
    if ($LASTEXITCODE -ne 0) { throw "fast-test 失败，退出码 $LASTEXITCODE" }
    Write-Host '[fast-test] 完成。单元覆盖率报告：backend/target/site/jacoco-unit/index.html'
} finally {
    Pop-Location
}
