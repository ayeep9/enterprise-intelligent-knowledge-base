#!/usr/bin/env bash
# 【E-04】日常开发门禁：只跑 @Tag("unit")，产出 target/site/jacoco-unit 报告。
# 不启动 Spring 上下文、不连接 Redis/Milvus/MinIO/Nacos。
set -euo pipefail
cd "$(dirname "$0")/.."
echo "[fast-test] 只执行 unit 层（integration 已排除）..."
mvn -o -q -f backend/pom.xml verify -Pfast-test
echo "[fast-test] 完成。单元覆盖率报告：backend/target/site/jacoco-unit/index.html"
