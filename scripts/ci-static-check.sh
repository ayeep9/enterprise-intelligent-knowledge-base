#!/usr/bin/env bash
# ===================================================================
# 【P5-05】发布前静态体检（三合一）：yaml 缩进 / 迁移脚本 / 看板 JSON
#
#   用法：
#     bash scripts/ci-static-check.sh                # 三个模块全跑
#     bash scripts/ci-static-check.sh --skip-dashboard   # 只跑 yaml + migration
#     bash scripts/ci-static-check.sh --verbose      # 透出 mvn 全量输出
#
#   退出码：
#     0  全部通过
#     1  有模块未通过（CI 用这个码阻断 static-check stage）
#     2  参数错误 / mvn 不可用
#
#   为什么单独成脚本：CI 里这是一个独立 stage（static-check），
#   与主编译/测试流水线并行——它只读文本，秒级完成，不需要数据库、
#   不需要 24MB 模型二进制，也不该被模型测试挡住。
#
#   注意：mvn 在 Windows 上是 .cmd，前面加 timeout 会 126，所以这里不套 timeout；
#   每一步的耗时都在 30s 量级，CI 侧用 stage 超时兜底。
# ===================================================================
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
BACKEND_DIR="${ROOT_DIR}/backend"
# 【P6-02 D6】审计目录用脚本自身位置推导，不依赖 maven.multiModuleProjectDirectory：
#   仓库里没有 .mvn 锚点，该属性随"从哪个目录执行 mvn"而变——从仓库根执行会得到
#   <repo>/app-boot/src/main/resources（不存在），审计器扫空目录后静默通过。
AUDIT_DIR="${BACKEND_DIR}/app-boot/src/main/resources"

VERBOSE=0
SKIP_DASHBOARD=0
for arg in "$@"; do
  case "${arg}" in
    --verbose|-v) VERBOSE=1 ;;
    --skip-dashboard) SKIP_DASHBOARD=1 ;;
    --help|-h)
      sed -n '2,18p' "${BASH_SOURCE[0]}"
      exit 0
      ;;
    *)
      echo "[P5-05 CI-STATIC][ERROR] 未知参数：${arg}（支持 --skip-dashboard / --verbose / --help）" >&2
      exit 2
      ;;
  esac
done

if ! command -v mvn >/dev/null 2>&1; then
  echo "[P5-05 CI-STATIC][ERROR] 未找到 mvn，请先配置 Maven 环境" >&2
  exit 2
fi

LOG_FILE="$(mktemp -t p505-static-XXXXXX.log)"
trap 'rm -f "${LOG_FILE}" "${MILVUS_CONFIG_REPORT:-}"' EXIT

MVN_ARGS=(-o test -Paudit-only "-Drag.audit.dir=${AUDIT_DIR}")
if [ "${SKIP_DASHBOARD}" -eq 1 ]; then
  MVN_ARGS+=(-Daudit.skip.dashboard=true)
fi

if [ ! -d "${AUDIT_DIR}" ]; then
  echo "[P5-05 CI-STATIC][ERROR] 审计目录不存在：${AUDIT_DIR}（脚本位置异常？）" >&2
  exit 2
fi

# -------------------------------------------------------------------
# 【P6-03 任务 3.2】Milvus 配置合法性校验（纯文本，秒级）
#
#   为什么放在这里而不是写成单测：配置错误是"提交时就该拦住"的问题，
#   等到跑测试才发现太晚；而这些参数一旦调错，线上表现是"删除挂 10 分钟"
#   或"冷却窗口形同虚设"，属最难排查的一类（P6-02 D5 实测踩过）。
#   范围与代码里的 safeXxx() 完全一致：范围内直接用，越界回落默认值，
#   这里在提交阶段就把"越界"拦下来，避免"以为改生效了其实回落了"。
# -------------------------------------------------------------------
MILVUS_OK=1
MILVUS_CONFIG_REPORT="$(mktemp -t p603-milvus-XXXXXX.log)"
MILVUS_YML="${AUDIT_DIR}/application.yml"

check_milvus_config() {
  if [ ! -f "${MILVUS_YML}" ]; then
    echo "缺少配置文件：${MILVUS_YML}" >> "${MILVUS_CONFIG_REPORT}"
    return 1
  fi
  # awk 解析 kb.milvus 段（含 retry 子块），按"名称-范围"表逐项校验
  awk -v report="${MILVUS_CONFIG_REPORT}" '
    function trim(s) { sub(/^[ \t]+/, "", s); sub(/[ \t]+$/, "", s); return s }
    function fail(msg) { print msg >> report; bad = 1 }
    function range(name, value, lo, hi) {
      if (value !~ /^-?[0-9]+$/) { fail(name " 必须是整数：当前=" value); return }
      if (value + 0 < lo || value + 0 > hi) {
        fail(name " 超出范围 [" lo "," hi "]：当前=" value "（越界会被回落默认值，等于没改）")
      }
    }
    BEGIN { in_milvus = 0; section = ""; bad = 0 }
    /^  milvus:[ \t]*$/ { in_milvus = 1; next }
    in_milvus == 1 && /^  [A-Za-z0-9_.-]+:/ { in_milvus = 0 }
    in_milvus == 1 {
      line = $0
      sub(/#.*/, "", line)
      if (line ~ /^[ \t]*$/) next
      if (line ~ /^    [A-Za-z0-9-]+:/) {
        pos = index(line, ":")
        section = trim(substr(line, 1, pos - 1))
        value = trim(substr(line, pos + 1))
        if (section == "retry") next
        if (section == "rpc-timeout-ms") range(section, value, 1000, 60000)
        else if (section == "sdk-max-retry-times") range(section, value, 0, 5)
        else if (section == "slow-call-threshold-ms") range(section, value, 100, 60000)
        else if (section == "destroy-max-concurrent") range(section, value, 1, 8)
        else if (section == "offline-threshold-seconds") range(section, value, 5, 3600)
        # 【P6-04】恢复窗口：小于 1s 等于没有窗口（请求直接同步重连，10s 慢请求回归）；
        # 静默窗口允许 0（=关闭静默），负数无意义
        else if (section == "recover-window-ms") range(section, value, 1000, 120000)
        else if (section == "recover-probe-timeout-ms") range(section, value, 200, 10000)
        else if (section == "cooldown-queue-max-size") range(section, value, 1, 10000)
        else if (section == "alert-silence-window-ms") range(section, value, 0, 3600000)
        # 【P6-05 任务 3.3】预热保护：窗口 <1s 等于没保护（Milvus 刚起来必然慢），
        # 开关只接受 true/false，写错会让 Spring 绑定失败后回落默认值，等于悄悄失效
        else if (section == "warmup-timeout-ms") range(section, value, 1000, 600000)
        # 【P6-06 D16】后台周期探活：间隔 <5s 会把探活变成 Milvus 的压力源；
        # 初始延迟 >=1s，避免与启动期建连/预检抢同一个 gRPC 通道
        else if (section == "probe-interval-ms") range(section, value, 5000, 600000)
        else if (section == "probe-initial-delay-ms") range(section, value, 1000, 600000)
        else if (section == "warmup-protection-enabled") {
          if (value != "true" && value != "false") {
            fail("warmup-protection-enabled 只接受 true/false：当前=" value)
          }
        }
        else if (section == "alert-webhook-url") {
          gsub(/[\x27"]/, "", value)
          if (value != "" && value !~ /^https?:\/\//) {
            fail("alert-webhook-url 必须以 http:// 或 https:// 开头（留空=只打日志）：当前=" value)
          }
        }
        next
      }
      if (line ~ /^      [A-Za-z0-9-]+:/ && section == "retry") {
        pos = index(line, ":")
        name = trim(substr(line, 1, pos - 1))
        value = trim(substr(line, pos + 1))
        if (name == "max-attempts") range("retry.max-attempts", value, 1, 5)
        else if (name == "backoff-ms") range("retry.backoff-ms", value, 0, 5000)
        else if (name == "failure-cooldown-ms") range("retry.failure-cooldown-ms", value, 1000, 60000)
      }
    }
    END { exit bad }
  ' "${MILVUS_YML}" || return 1

  # 【P6-04 任务 5.2】按知识库补偿限流：<=0 视为关闭（合法），但窗口必须 >=1s，
  # 否则"每秒清零"等于没有限流；上限收敛到 1000 次/窗口。
  awk -v report="${MILVUS_CONFIG_REPORT}" '
    function trim(s) { sub(/^[ \t]+/, "", s); sub(/[ \t]+$/, "", s); return s }
    function fail(msg) { print msg >> report; bad = 1 }
    BEGIN { in_gc = 0; bad = 0 }
    /^    gc:[ \t]*$/ { in_gc = 1; next }
    in_gc == 1 && /^    [A-Za-z0-9_.-]+:/ { in_gc = 0 }
    in_gc == 1 {
      line = $0
      sub(/#.*/, "", line)
      if (line ~ /^[ \t]*$/) next
      pos = index(line, ":")
      if (pos <= 0) next
      name = trim(substr(line, 1, pos - 1))
      value = trim(substr(line, pos + 1))
      if (name == "kb-compensation-limit") {
        if (value !~ /^-?[0-9]+$/) fail("kb-compensation-limit 必须是整数：当前=" value)
        else if (value + 0 > 1000) fail("kb-compensation-limit 上限 1000：当前=" value)
      } else if (name == "kb-compensation-window-seconds") {
        if (value !~ /^-?[0-9]+$/) fail("kb-compensation-window-seconds 必须是整数：当前=" value)
        else if (value + 0 < 1) fail("kb-compensation-window-seconds 不能为 0 或负数（会退化成不限流）：当前=" value)
      }
    }
    END { exit bad }
  ' "${MILVUS_YML}" || return 1
  return 0
}

if ! check_milvus_config; then
  MILVUS_OK=0
fi

echo "----------------------------------------------------------------"
if [ "${MILVUS_OK}" -eq 1 ]; then
  echo "[P6-05 MILVUS-CONFIG][OK] 冷却/重试/销毁/预热参数均合法"
else
  echo "[P6-05 MILVUS-CONFIG][FAIL] 检测到非法配置："
  sed 's/^/    - /' "${MILVUS_CONFIG_REPORT}"
fi
echo "----------------------------------------------------------------"

echo "[P5-05 CI-STATIC] 开始静态体检 | 仓库=${ROOT_DIR} | 审计目录=${AUDIT_DIR} | 跳过看板=${SKIP_DASHBOARD}"
cd "${BACKEND_DIR}" || exit 2
mvn "${MVN_ARGS[@]}" > "${LOG_FILE}" 2>&1
RC=$?

if [ "${VERBOSE}" -eq 1 ]; then
  cat "${LOG_FILE}"
else
  grep -aE "AUDIT-(YAML|MIGRATION|DASHBOARD)|CONFIG-AUDIT|MIGRATION-AUDIT|DASHBOARD-AUDIT|Tests run:|BUILD |ERROR\]" "${LOG_FILE}" || true
fi

# 按模块输出结论：审计器自己会把明细打进日志，这里只做"哪个模块挂了"的索引
yaml_ok=0
migration_ok=0
dashboard_ok=0
# 只认 ASCII 标记：Windows 控制台/Maven 输出是 GBK，中文 grep 必然错配（踩过一次，
# 三个模块全打印 FAIL 但实际 14 个用例全绿）。审计器的 describe() 会把结论写成
# [AUDIT-YAML][OK|FAIL] / [AUDIT-MIGRATION][...] / [AUDIT-DASHBOARD][...]，这里只认它。
grep -aq "\[AUDIT-MIGRATION\]\[OK\]" "${LOG_FILE}" && migration_ok=1
grep -aq "\[AUDIT-DASHBOARD\]\[OK\]" "${LOG_FILE}" && dashboard_ok=1
grep -aq "\[AUDIT-YAML\]\[OK\]" "${LOG_FILE}" && yaml_ok=1
# 跳过看板时认为该模块"未执行"，不计为失败
if [ "${SKIP_DASHBOARD}" -eq 1 ]; then
  dashboard_ok=1
fi

echo "----------------------------------------------------------------"
echo "[P5-05 CI-STATIC] yaml-audit       $([ "${yaml_ok}" -eq 1 ] && echo OK || echo FAIL)"
echo "[P5-05 CI-STATIC] migration-audit  $([ "${migration_ok}" -eq 1 ] && echo OK || echo FAIL)"
if [ "${SKIP_DASHBOARD}" -eq 1 ]; then
  echo "[P5-05 CI-STATIC] dashboard-audit  SKIPPED（--skip-dashboard）"
else
  echo "[P5-05 CI-STATIC] dashboard-audit  $([ "${dashboard_ok}" -eq 1 ] && echo OK || echo FAIL)"
fi
echo "----------------------------------------------------------------"

if [ "${RC}" -ne 0 ] || [ "${MILVUS_OK}" -ne 1 ]; then
  echo "[P5-05 CI-STATIC][FAIL] 静态体检未通过（mvn exit=${RC} | milvus-config=$([ "${MILVUS_OK}" -eq 1 ] && echo OK || echo FAIL)）"
  echo "  常见原因："
  echo "    1) application*.yml 缩进不是 2 的倍数 / app.rag 被缩进到 app.base 下"
  echo "    2) db/*.sql 版本号重复、文件名不合规、出现 DROP TABLE"
  echo "    3) 看板 panel id 重复、缺 type/gridPos、指标名后缀不合规"
  echo "    4) kb.milvus 的冷却/重试/销毁参数越界或类型不对（见上方 MILVUS-CONFIG 明细）"
  exit 1
fi

echo "[P5-05 CI-STATIC][OK] 静态体检全部通过"
exit 0
