#!/usr/bin/env bash
# ===================================================================
# 【P4-07】启动企业微信告警转发器（compose monitor profile 里的 wecom-relay 服务）
#
# 只起 relay 本身时用它；要连 Alertmanager/Prometheus/Grafana 一起起，
# 直接用 scripts/observability-up.sh。
#
# 用法：
#   bash scripts/relay-up.sh                         # 构建并后台启动
#   bash scripts/relay-up.sh --url https://qyapi...  # 临时注入真实机器人（只影响本次 .env 之外的环境）
#   bash scripts/relay-up.sh --mock                  # 强制 mock（不真发消息）
#   bash scripts/relay-up.sh --no-build              # 跳过镜像构建
#   bash scripts/relay-up.sh --logs                  # 启动后跟随日志
# ===================================================================
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
COMPOSE_FILE="${ROOT_DIR}/docker/isolated/docker-compose.yml"
ENV_FILE="${ROOT_DIR}/docker/isolated/.env"
BUILD="true"
FOLLOW="false"
ROBOT_URL=""
FORCE_MOCK=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --url) ROBOT_URL="${2:-}"; shift 2 ;;
    --mock) FORCE_MOCK="true"; shift ;;
    --no-build) BUILD="false"; shift ;;
    --logs) FOLLOW="true"; shift ;;
    -h|--help) sed -n '2,14p' "$0"; exit 0 ;;
    *) echo "未知参数: $1" >&2; exit 2 ;;
  esac
done

[[ -f "$ENV_FILE" ]] || { echo "[P4-07] 缺少 $ENV_FILE（先 cp .env.example .env）" >&2; exit 1; }

cd "$ROOT_DIR"
ARGS=(compose -f "$COMPOSE_FILE" --env-file "$ENV_FILE" --profile monitor)

if [[ "$BUILD" == "true" ]]; then
  echo "[P4-07] 构建 wecom-relay 镜像…"
  # relay 只需要 python 标准库，构建很快；单独 build 避免把 backend 也重建
  "${ARGS[@]}" build wecom-relay
fi

# 临时覆盖只在本次命令生效：不写入 .env，避免把真实机器人地址落到工作区
export_args=(up -d wecom-relay)
if [[ -n "$ROBOT_URL" ]]; then
  export WECOM_ROBOT_URL="$ROBOT_URL"
  echo "[P4-07] 本次会话注入 WECOM_ROBOT_URL（不入库）"
fi
if [[ -n "$FORCE_MOCK" ]]; then
  export RELAY_MOCK="true"
fi

"${ARGS[@]}" "${export_args[@]}"

echo "[P4-07] 等待 /health…"
for _ in $(seq 1 20); do
  if curl -fsS -m 2 http://127.0.0.1:19099/health >/dev/null 2>&1; then
    echo "[P4-07] relay 就绪：http://127.0.0.1:19099/health"
    curl -sS http://127.0.0.1:19099/health; echo
    if [[ "$FOLLOW" == "true" ]]; then
      "${ARGS[@]}" logs -f wecom-relay
    fi
    exit 0
  fi
  sleep 1
done

echo "[P4-07] relay 未在 20s 内就绪，查看日志：" >&2
"${ARGS[@]}" logs --tail 50 wecom-relay >&2 || true
exit 1
