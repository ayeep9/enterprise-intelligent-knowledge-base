#!/usr/bin/env bash
# ===================================================================
# 【P6-02 D6】离线模型门禁（bundle 基线 + 真实 ONNX 冒烟）
#
#   背景：T-001 台账 D6——从仓库根执行门禁时 ${maven.multiModuleProjectDirectory}
#   指向仓库根，data/models 不存在，模型用例用 Assumptions 静默跳过，
#   "门禁通过"实际一条断言都没跑。
#
#   本脚本做三件事：
#     1) 用脚本自身位置定位 BACKEND_DIR / MODEL_DIR，不依赖 mvn 的启动目录；
#     2) 用 -f 显式指定 backend/pom.xml，从仓库根或 backend 目录执行都走同一条路径；
#     3) 用 -Drag.model.dir 传绝对路径 + -Pmodel-test（rag.model.strict=true），
#        模型缺失时用例直接失败（退出码非 0），不再静默跳过。
#
#   用法：
#     bash scripts/model-test.sh                 # 门禁：缺模型即失败
#     bash scripts/model-test.sh --print-baseline # 打印基线表（只打印不断言）
#     bash scripts/model-test.sh --verbose       # 透出 mvn 全量输出
#
#   退出码：0=通过；1=模型缺失/断言失败；2=参数或环境错误（mvn 不存在、目录不对）
# ===================================================================
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
BACKEND_DIR="${ROOT_DIR}/backend"
MODEL_DIR="${BACKEND_DIR}/data/models"

VERBOSE=0
PRINT_BASELINE=0
for arg in "$@"; do
  case "${arg}" in
    --verbose|-v) VERBOSE=1 ;;
    --print-baseline) PRINT_BASELINE=1 ;;
    --help|-h)
      sed -n '2,21p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
      exit 0
      ;;
    *)
      echo "[P6-02 MODEL-TEST][ERROR] 未知参数：${arg}（支持 --print-baseline / --verbose / --help）" >&2
      exit 2
      ;;
  esac
done

if ! command -v mvn >/dev/null 2>&1; then
  echo "[P6-02 MODEL-TEST][ERROR] 未找到 mvn，请先配置 Maven 环境" >&2
  exit 2
fi
if [ ! -f "${BACKEND_DIR}/pom.xml" ]; then
  echo "[P6-02 MODEL-TEST][ERROR] 找不到 backend/pom.xml：${BACKEND_DIR}" >&2
  exit 2
fi

MVN_ARGS=(-o -f "${BACKEND_DIR}/pom.xml" test -Pmodel-test "-Drag.model.dir=${MODEL_DIR}")
if [ "${PRINT_BASELINE}" -eq 1 ]; then
  MVN_ARGS+=(-Dtest=ModelBundleCheckTest -Dprint.baseline=true)
fi

echo "[P6-02 MODEL-TEST] 模型目录=${MODEL_DIR} | strict=on（缺失即失败）"
if [ ! -f "${MODEL_DIR}/bge-small-zh-v1.5.onnx" ]; then
  echo "[P6-02 MODEL-TEST][WARN] 未发现 bge-small-zh-v1.5.onnx——门禁将按 strict 口径判失败（预期行为）" >&2
fi

LOG_FILE="$(mktemp -t p602-model-XXXXXX.log)"
trap 'rm -f "${LOG_FILE}"' EXIT

if [ "${VERBOSE}" -eq 1 ]; then
  mvn "${MVN_ARGS[@]}" 2>&1 | tee "${LOG_FILE}"
  RC=${PIPESTATUS[0]}
else
  mvn "${MVN_ARGS[@]}" > "${LOG_FILE}" 2>&1
  RC=$?
  grep -aE "MODEL-TEST|Tests run:|BUILD |ERROR\]|model\"|TC-MB|TC-ORM" "${LOG_FILE}" || true
fi

if [ "${RC}" -ne 0 ]; then
  echo "[P6-02 MODEL-TEST][FAIL] 模型门禁未通过（mvn exit=${RC}）"
  echo "  排查顺序："
  echo "    1) backend/data/models 下是否有 bge-small-zh-v1.5.onnx + vocab.txt（见 docker/isolated/models/README.md）"
  echo "    2) 模型字节数/md5 是否与基线一致（bash scripts/model-test.sh --print-baseline 可打印当前值）"
  echo "    3) 若是路径问题，用 -Drag.model.dir=<绝对路径> 覆盖后重跑"
  exit 1
fi

echo "[P6-02 MODEL-TEST][OK] 模型门禁全部通过"

# -------------------------------------------------------------------
# 【P6-03 任务 3.3】Milvus SDK 连通性轻量探测（不依赖模型文件）
#
#   单独跑一个用例：只验证"SDK 还能建连并读集合列表"，2s 超时。
#   没有 Milvus 的环境里用例会用 Assumptions 跳过（退出码 0），
#   因此这里不会因为"本地没起 Milvus"把门禁判红——真正的故障判定
#   交给实机测试与 app.milvus.client_state 指标。
# -------------------------------------------------------------------
echo "[P6-03 MILVUS-CONNECT] 开始 SDK 连通性探测（2s 超时，无 Milvus 时自动跳过）"
MVN_ARGS_CONNECT=(-o -f "${BACKEND_DIR}/pom.xml" test -Pmodel-test -Dtest=MilvusSdkConnectivityTest)
CONNECT_LOG="$(mktemp -t p603-milvus-connect-XXXXXX.log)"
trap 'rm -f "${LOG_FILE}" "${CONNECT_LOG}"' EXIT
if [ "${VERBOSE}" -eq 1 ]; then
  mvn "${MVN_ARGS_CONNECT[@]}" 2>&1 | tee "${CONNECT_LOG}"
  CONNECT_RC=${PIPESTATUS[0]}
else
  mvn "${MVN_ARGS_CONNECT[@]}" > "${CONNECT_LOG}" 2>&1
  CONNECT_RC=$?
  grep -aE "MILVUS-CONNECT|Tests run:|BUILD |ERROR\]" "${CONNECT_LOG}" || true
fi
if [ "${CONNECT_RC}" -ne 0 ]; then
  echo "[P6-03 MILVUS-CONNECT][FAIL] SDK 连通性探测执行失败（mvn exit=${CONNECT_RC}）"
  echo "  排查顺序："
  echo "    1) milvus-sdk-java 依赖是否被裁剪/版本冲突（backend/pom.xml 的 milvus.version）"
  echo "    2) 用例类是否还在 backend/app-boot/src/test/java/com/enterprise/kb/rag/model/MilvusSdkConnectivityTest.java"
  exit 1
fi
echo "[P6-03 MILVUS-CONNECT][OK] 探测用例执行完成（连不上会记为 skip，不阻断门禁）"

# -------------------------------------------------------------------
# 【P6-04 任务 4.4】状态机轻量流转（纯内存，不依赖模型与 Milvus）
#
#   覆盖 P6-04 新增的时序边界：冷却结束进入恢复窗口、窗口内快速失败、
#   非法状态跃迁被拒、冷却队列溢出丢弃、清队列不动冷却、reset 全清。
#   这些分支只在故障时序下出现，普通单测容易漏，放进发版门禁强制走一遍。
# -------------------------------------------------------------------
echo "[P6-04 MILVUS-STATE] 开始状态机流转用例（纯内存，无需 Milvus）"
MVN_ARGS_STATE=(-o -f "${BACKEND_DIR}/pom.xml" test -Pmodel-test
  -Dtest=MilvusStateMachineTest -DfailIfNoSpecifiedTests=false)
STATE_LOG="$(mktemp -t p604-milvus-state-XXXXXX.log)"
trap 'rm -f "${LOG_FILE}" "${CONNECT_LOG}" "${STATE_LOG}"' EXIT
if [ "${VERBOSE}" -eq 1 ]; then
  mvn "${MVN_ARGS_STATE[@]}" 2>&1 | tee "${STATE_LOG}"
  STATE_RC=${PIPESTATUS[0]}
else
  mvn "${MVN_ARGS_STATE[@]}" > "${STATE_LOG}" 2>&1
  STATE_RC=$?
  grep -aE "MILVUS-STATE|Tests run:|BUILD |ERROR\]" "${STATE_LOG}" || true
fi
if [ "${STATE_RC}" -ne 0 ]; then
  echo "[P6-04 MILVUS-STATE][FAIL] 状态机流转用例未通过（mvn exit=${STATE_RC}）"
  echo "  排查顺序："
  echo "    1) 是否改动了 MilvusClientProvider 的 transitionAllowed / publishState 守卫"
  echo "    2) backend/storage-adapter/src/test/java/com/enterprise/kb/vector/config/MilvusStateMachineTest.java 是否还在"
  exit 1
fi
echo "[P6-04 MILVUS-STATE][OK] 状态机流转用例通过"

exit 0
