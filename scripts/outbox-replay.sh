#!/usr/bin/env bash
# =============================================================================
# 【P4-04】检索历史死信重放脚本
#
# 背景：P4-03 的 outbox 死信（status=DEAD）原先只能连库改状态，既无审计也易误操作。
# 本脚本只是 HTTP 客户端，真正的状态机与权限校验在 /api/rag/outbox/* 接口里
# （需要 rag:outbox:operate 权限，仅 ROLE_ADMIN）。
#
# 用法：
#   scripts/outbox-replay.sh --id 123                     重放单条
#   scripts/outbox-replay.sh --limit 10                   批量重放（上限 50）
#   scripts/outbox-replay.sh --list                       只列死信
#   scripts/outbox-replay.sh --id 123 --base-url http://127.0.0.1:18080
#
# 认证：优先用环境变量 OUTBOX_TOKEN（已有 JWT）；否则用 --user/--password 登录换取
#      （默认 admin/123456，仅隔离环境使用）。
#
# 风险提示：重放会再次执行历史落库，可能产生重复的检索历史行，属于预期行为。
# =============================================================================
set -euo pipefail

BASE_URL="${OUTBOX_BASE_URL:-http://127.0.0.1:18080}"
TOKEN="${OUTBOX_TOKEN:-}"
USER_NAME="${OUTBOX_USER:-admin}"
PASSWORD="${OUTBOX_PASSWORD:-}"
MODE=""
TARGET_ID=""
LIMIT="10"

usage() {
  sed -n '2,30p' "$0" | sed 's/^# \{0,1\}//'
  exit "${1:-0}"
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --id) TARGET_ID="${2:-}"; MODE="single"; shift 2 ;;
    --limit) LIMIT="${2:-10}"; MODE="${MODE:-batch}"; shift 2 ;;
    --list) MODE="list"; shift ;;
    --base-url) BASE_URL="${2:-}"; shift 2 ;;
    --token) TOKEN="${2:-}"; shift 2 ;;
    --user) USER_NAME="${2:-}"; shift 2 ;;
    --password) PASSWORD="${2:-}"; shift 2 ;;
    -h|--help) usage 0 ;;
    *) echo "未知参数：$1（--help 查看用法）" >&2; exit 2 ;;
  esac
done

if [[ -z "$MODE" ]]; then
  echo "必须指定 --id / --limit / --list 之一" >&2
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
    echo "== 重放 outboxId=${TARGET_ID} =="
    curl -sS -m 15 -X POST "${AUTH[@]}" \
      -H 'Content-Type: application/json' -d '{}' \
      "$BASE_URL/api/rag/outbox/replay/${TARGET_ID}"
    echo
    ;;
  batch)
    echo "== 批量重放（limit=${LIMIT}，接口上限 50）=="
    curl -sS -m 30 -X POST "${AUTH[@]}" \
      -H 'Content-Type: application/json' -d '{}' \
      "$BASE_URL/api/rag/outbox/replay-batch?limit=${LIMIT}"
    echo
    ;;
esac
