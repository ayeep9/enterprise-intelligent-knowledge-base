#!/usr/bin/env bash
# ===================================================================
# 【P5-03】YAML 配置缩进审计（一键校验所有 application*.yml）
#
# 【为什么需要这个脚本】
#   P5-02 修掉过一个沉默很久的缺陷：application.yml 里 `app: → rag:` 用了 4 空格，
#   被解析成 `app.base.rag.*`，于是 `app.rag.retrieval/model/retrieval-history`
#   的默认值从未生效。YAML 语法合法、服务照常启动，只有"改了配置没反应"这一个症状。
#   缩进这类错误靠肉眼 review 抓不住，必须机器扫。
#
# 【它做什么】
#   跑 ConfigYamlAuditorTest：扫描 backend/app-boot/src/main/resources/application*.yml，
#   检查 ① 顶层 key 重复 ② Tab / 奇数缩进 ③ 已知错层路径（app.base.rag.* 等）。
#   只读，不改任何文件。
#
# 【为什么不进 fast-test】
#   这是"发布前体检"：扫的是真实配置，断言的是"仓库当前状态"。
#   放在日常 fast-test 里会让任何一次临时改配置都变成红灯，反而逼人绕过门禁。
#   因此单独用 -Pmodel-test 触发（该 profile 不排除 audit 组）。
#
# 用法：
#   bash scripts/audit-yaml-indent.sh              # 审计真实配置
#   bash scripts/audit-yaml-indent.sh --verbose    # 打印每个文件的命中明细
#
# 退出码：0=通过；非 0=发现违规（mvn 测试失败）
# ===================================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
BACKEND_DIR="${REPO_ROOT}/backend"

VERBOSE=0
for arg in "$@"; do
  case "${arg}" in
    --verbose|-v) VERBOSE=1 ;;
    --help|-h)
      sed -n '2,30p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
      exit 0
      ;;
    *)
      echo "[P5-03 AUDIT][ERROR] 未知参数：${arg}（支持 --verbose / --help）" >&2
      exit 2
      ;;
  esac
done

if [[ ! -d "${BACKEND_DIR}" ]]; then
  echo "[P5-03 AUDIT][ERROR] 找不到 backend 目录：${BACKEND_DIR}" >&2
  exit 2
fi

echo "[P5-03 AUDIT] 开始审计 YAML 缩进 | 目录=${BACKEND_DIR}/app-boot/src/main/resources"
cd "${BACKEND_DIR}"

if [[ "${VERBOSE}" -eq 1 ]]; then
  mvn -o test -Pmodel-test -Dtest=ConfigYamlAuditorTest
  exit $?
fi

# 默认只输出审计摘要：过滤掉 mvn 的进度噪音，但失败时把关键行原样透出
set +e
OUTPUT="$(mvn -o test -Pmodel-test -Dtest=ConfigYamlAuditorTest 2>&1)"
STATUS=$?
set -e

echo "${OUTPUT}" | grep -E "CONFIG-AUDIT|Tests run:|BUILD |ERROR\]" | head -40 || true

if [[ ${STATUS} -ne 0 ]]; then
  echo "[P5-03 AUDIT][FAIL] 发现 YAML 缩进/结构问题，详见上方违规清单（path / 预期 / 实际）" >&2
  exit "${STATUS}"
fi

echo "[P5-03 AUDIT][OK] 全部 application*.yml 通过缩进审计"
