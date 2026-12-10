#!/usr/bin/env bash
# ===================================================================
# 【P4-07】停止企业微信告警转发器
#
# 默认只停 relay（保留统计日志在容器里，便于事后 docker logs 查看）；
# --with-stack 连监控栈一起停（Prometheus/Grafana/Alertmanager）。
# ===================================================================
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
COMPOSE_FILE="${ROOT_DIR}/docker/isolated/docker-compose.yml"
ENV_FILE="${ROOT_DIR}/docker/isolated/.env"
WITH_STACK="false"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --with-stack) WITH_STACK="true"; shift ;;
    -h|--help) sed -n '2,9p' "$0"; exit 0 ;;
    *) echo "未知参数: $1" >&2; exit 2 ;;
  esac
done

cd "$ROOT_DIR"
ARGS=(compose -f "$COMPOSE_FILE" --env-file "$ENV_FILE" --profile monitor)

if [[ "$WITH_STACK" == "true" ]]; then
  # 只停监控栈四件套，不碰 mysql/redis/milvus/backend
  "${ARGS[@]}" stop wecom-relay alertmanager prometheus grafana || true
  "${ARGS[@]}" rm -f wecom-relay alertmanager prometheus grafana || true
  echo "[P4-07] 监控栈已停止"
else
  "${ARGS[@]}" stop wecom-relay || true
  "${ARGS[@]}" rm -f wecom-relay || true
  echo "[P4-07] relay 已停止"
fi

# relay 无持久化：统计只在内存里，停掉即清零，这里明确提示，避免误当审计数据
echo "[P4-07] 注意：relay 的累计统计已随容器销毁（仅作看板参考，不作为审计数据源）"
