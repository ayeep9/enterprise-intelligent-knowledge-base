#!/usr/bin/env bash
# =============================================================================
# 【P4-04】检索历史死信丢弃脚本
#
# 与 outbox-replay.sh 互补：重放是"再试一次"，丢弃是"认了，别再试"。
# 状态机 DEAD -> DISCARDED（终态，保留行供审计），非 DEAD 一律拒绝。
#
# 用法：
#   scripts/outbox-discard.sh --id 123 --reason "payload 缺字段，人工确认放弃"
#   scripts/outbox-discard.sh --id 123                    不写原因（接口会补默认文案）
#
# 认证同 replay 脚本：OUTBOX_TOKEN 优先，否则 --user/--password 登录。
# =============================================================================
set -euo pipefail

BASE_URL="${OUTBOX_BASE_URL:-http://127.0.0.1:18080}"
TOKEN="${OUTBOX_TOKEN:-}"
USER_NAME="${OUTBOX_USER:-admin}"
PASSWORD="${OUTBOX_PASSWORD:-}"
MODE=""
TARGET_ID=""
LIMIT="10"
REASON=""

usage() {
  sed -n '2,30p' "$0" | sed 's/^# \{0,1\}//'
  exit "${1:-0}"
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --id) TARGET_ID="${2:-}"; MODE="single"; shift 2 ;;
    --limit) LIMIT="${2:-10}"; MODE="${MODE:-single}"; shift 2 ;;
    --list) MODE="list"; shift ;;
    --base-url) BASE_URL="${2:-}"; shift 2 ;;
    --token) TOKEN="${2:-}"; shift 2 ;;
    --user) USER_NAME="${2:-}"; shift 2 ;;
    --password) PASSWORD="${2:-}"; shift 2 ;;
    -h|--help) usage 0 ;;
    *) echo "未知参数：$1（--help 查看用法）" >&2; exit 2 ;;
  esac
done

if [[ -z "$TARGET_ID" && "$MODE" != "list" ]]; then
  echo "必须指定 --id 或 --list" >&2
  usage 2
fi

if [[ -z "$MODE" ]]; then
  echo "必须指定 --id 或 --list" >&2
  usage 2
fi

if ! command -v curl >/dev/null 2>&1; then
  echo "未找到 curl，无法调用接口" >&2
  exit 3
fi

json_get() {
  # 极简 JSON 取值：避免脚本依赖 jq（运维机器上不一定有）
  local body="$1" key="$2"
  printf '%s' "$body" | tr -d '\n' | sed -n "s/.*\"$key\":\"\([^\"]*\)\".*/\1/p"
}

login() {
  local resp
  resp="$(curl -sS -m 10 -H 'Content-Type: application/json' \
      -d "{\"username\":\"$USER_NAME\",\"password\":\"$PASSWORD\"}" \
      "$BASE_URL/api/auth/login")" || { echo "登录请求失败：$BASE_URL" >&2; exit 4; }
  local token
  token="$(json_get "$resp" token)"
  if [[ -z "$token" ]]; then
    echo "登录未取到 token，响应：$resp" >&2
    exit 4
  fi
  printf '%s' "$token"
}

if [[ -z "$TOKEN" ]]; then
  TOKEN="$(login)"
fi

AUTH=(-H "Authorization: Bearer $TOKEN")

case "$MODE" in
  list)
    echo "== 死信列表（limit=${LIMIT}）=="
    curl -sS -m 15 "${AUTH[@]}" "$BASE_URL/api/rag/outbox/dead?limit=${LIMIT}"
    echo
    ;;
  single)
    echo "== 丢弃 outboxId=${TARGET_ID} =="
    url="$BASE_URL/api/rag/outbox/discard/${TARGET_ID}"
    if [[ -n "$REASON" ]]; then
      # reason 里可能有空格/中文，交给 curl --data-urlencode 处理
      curl -sS -m 15 -X POST "${AUTH[@]}" -G --data-urlencode "reason=${REASON}" "$url"
    else
      curl -sS -m 15 -X POST "${AUTH[@]}" -H 'Content-Type: application/json' -d '{}' "$url"
    fi
    echo
    ;;
  *) echo "未知模式：$MODE" >&2; exit 2 ;;
esac
