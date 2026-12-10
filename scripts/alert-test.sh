#!/usr/bin/env bash
# ===================================================================
# 【P4-06 / P4-07】告警触达自检：往"Alertmanager → 转发器 → 企业微信"链路投一条假告警
#
# 用途：不依赖真实故障，验证 webhook 通道是否通、markdown 渲染是否完整。
# 注意：本脚本只发一条**合成**告警，不会改动 Prometheus 规则，也不会写入任何业务库。
#
# 用法：
#   bash scripts/alert-test.sh                          # 默认打本机转发器 127.0.0.1:19099
#   bash scripts/alert-test.sh --url http://host:19099/alerts
#   bash scripts/alert-test.sh --dry-run                # 只打印 payload，不发请求
#   bash scripts/alert-test.sh --severity critical
#   bash scripts/alert-test.sh --resolved               # 验证【已恢复】通知（含持续时长）
#   bash scripts/alert-test.sh --resolved --severity critical --duration-minutes 12
#
# 退出码：0 = 投递成功；1 = 转发器未就绪/返回非 200；2 = 参数错误
# ===================================================================
set -euo pipefail

URL="http://127.0.0.1:19099/alerts"
SEVERITY="warning"
ALERTNAME="RagOutboxDeadLetterBacklog"
DRY_RUN="false"
RESOLVED="false"
DURATION_MINUTES="12"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --url) URL="${2:-}"; shift 2 ;;
    --severity) SEVERITY="${2:-warning}"; shift 2 ;;
    --alertname) ALERTNAME="${2:-RagOutboxDeadLetterBacklog}"; shift 2 ;;
    --resolved) RESOLVED="true"; shift ;;
    --duration-minutes) DURATION_MINUTES="${2:-12}"; shift 2 ;;
    --dry-run) DRY_RUN="true"; shift ;;
    -h|--help) sed -n '2,22p' "$0"; exit 0 ;;
    *) echo "未知参数: $1" >&2; exit 2 ;;
  esac
done

case "$SEVERITY" in
  critical)
    SUMMARY="合成告警测试：检索错误率超过 5%"
    # 同理，runbook 里也不能出现未转义的双引号：用单引号包 PromQL 标签值
    RUNBOOK="查看 app_rag_retrieval_total{outcome!='SUCCESS'} 的分源分布，确认是向量路还是 BM25 路失败"
    # 注意：PromQL 里用单引号，避免把 JSON 字符串的引号提前闭合（首版就栽在这）
    PROMQL="sum(rate(app_rag_retrieval_total{outcome!='SUCCESS'}[1m])) / sum(rate(app_rag_retrieval_total[1m]))"
    THRESHOLD="> 5% 持续 1min"
    ;;
  *)
    SUMMARY="合成告警测试：检索历史死信堆积 11 条（阈值 10）"
    RUNBOOK="bash scripts/outbox-replay.sh --list 先看清楚，再决定重放或丢弃"
    PROMQL="app_rag_outbox_dead_rows_value"
    THRESHOLD="> 10 持续 2min"
    ;;
esac

if [[ "$RESOLVED" == "true" ]]; then
  STATUS="resolved"
  ALERT_STATE="resolved"
  PREFIX="【已恢复】合成"
  SUMMARY="合成恢复测试：${SUMMARY}"
  # endsAt 用当前时间，startsAt 回退 N 分钟 —— 转发器据此算"持续时长"
  NOW="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  STARTS_AT="$(date -u -d "-${DURATION_MINUTES} minutes" +%Y-%m-%dT%H:%M:%SZ 2>/dev/null \
    || date -u -v-"${DURATION_MINUTES}"M +%Y-%m-%dT%H:%M:%SZ)"
  ENDS_AT="$NOW"
else
  STATUS="firing"
  ALERT_STATE="firing"
  PREFIX="合成"
  NOW="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  STARTS_AT="$NOW"
  ENDS_AT="0001-01-01T00:00:00Z"
fi

PAYLOAD=$(cat <<JSON
{
  "version": "4",
  "status": "${STATUS}",
  "receiver": "wecom",
  "groupKey": "{}:{alertname=\"${ALERTNAME}\"}",
  "truncatedAlerts": 0,
  "alerts": [
    {
      "status": "${ALERT_STATE}",
      "labels": {
        "alertname": "${ALERTNAME}",
        "severity": "${SEVERITY}",
        "component": "rag-history-outbox",
        "application": "kb-backend",
        "instance": "rag-dev-backend:8080",
        "job": "kb-backend",
        "source": "alert-test.sh"
      },
      "annotations": {
        "summary": "${SUMMARY}",
        "description": "本消息由 scripts/alert-test.sh 合成，用于验证 webhook 通道；无需处置。",
        "runbook": "${RUNBOOK}",
        "promql": "${PROMQL}",
        "threshold": "${THRESHOLD}"
      },
      "startsAt": "${STARTS_AT}",
      "endsAt": "${ENDS_AT}",
      "generatorURL": "http://127.0.0.1:19090/graph"
    }
  ]
}
JSON
)

echo "[P4-07] 目标地址 = ${URL}"
echo "[P4-07] 告警       = ${ALERTNAME} (${SEVERITY}) 状态=${STATUS}"

if [[ "$DRY_RUN" == "true" ]]; then
  echo "[P4-07] --dry-run：以下 payload 未发送"
  printf '%s\n' "$PAYLOAD"
  exit 0
fi

RESP="$(curl -sS -m 10 -X POST "$URL" \
  -H 'Content-Type: application/json' \
  --data-binary "$PAYLOAD" -w '\n%{http_code}')"
CODE="$(printf '%s' "$RESP" | tail -n1)"
BODY="$(printf '%s' "$RESP" | sed '$d')"

echo "[P4-07] HTTP = ${CODE}"
echo "[P4-07] 响应 = ${BODY}"

if [[ "$CODE" != "200" ]]; then
  echo "[P4-07] 失败：转发器未就绪或地址不对（先跑 bash scripts/relay-up.sh）" >&2
  exit 1
fi
echo "[P4-07] 成功：${PREFIX}告警已投递到转发器（mock 模式可在转发器日志/JSONL 里核对 markdown）"
