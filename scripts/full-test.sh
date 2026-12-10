#!/usr/bin/env bash
# 【E-04】交付/回归验收：UT + IT 全量，两份独立覆盖率报告。
# 需要可用的隔离中间件栈（Redis 16380 / Milvus 19532 / MinIO 19002 / Nacos 28848）。
set -euo pipefail
cd "$(dirname "$0")/.."
echo "[full-test] unit + integration 全量执行（IT 失败不阻断，见 failsafe testFailureIgnore）..."
mvn -o -f backend/pom.xml verify -Pfull-test
echo "[full-test] 完成。报告：backend/target/site/jacoco-unit/index.html 与 backend/target/site/jacoco-it/index.html"
