#!/usr/bin/env bash
# =============================================================================
# 【P5-02】旧版本检索缓存 key 清理脚本（默认 dry-run）
#
# 背景：P5-01 把缓存指纹升到 v3 并统一了"因子参与 key"的口径，旧 key 只能等 TTL
#       自然过期。运维需要一个"按前缀批量清"的入口，但删除不可逆，所以：
#         - 默认 dry-run：只扫描并打印数量/样例，不删任何东西；
#         - --execute：真正删除，且单次上限 1000，超出必须用 --pattern 缩小范围；
#         - 连接信息只读环境变量，仓库里零密码、零地址。
#
# 用法：
#   bash scripts/cache-legacy-purge.sh                        # dry-run，默认前缀
#   bash scripts/cache-legacy-purge.sh --pattern 'kb:rag:cache:*'
#   bash scripts/cache-legacy-purge.sh --execute --pattern 'kb:rag:cache:*'
#
# 环境变量（全部可选，未设置走默认）：
#   RAG_CACHE_REDIS_CLI        宿主 redis-cli 路径（存在则优先用，否则走 docker exec）
#   RAG_CACHE_REDIS_CONTAINER  docker 容器名（默认 rag-dev-redis）
#   RAG_CACHE_REDIS_HOST       容器内 Redis 主机（默认 127.0.0.1）
#   RAG_CACHE_REDIS_PORT       容器内 Redis 端口（默认 6379，isolated 栈是 6379）
#   RAG_CACHE_REDIS_PASSWORD   Redis 密码（只从 env 读，不落盘）
#   RAG_CACHE_LEGACY_PATTERN   默认扫描前缀（默认 kb:rag:cache:*）
#   RAG_METRIC_ENDPOINT        【P5-03】指标上报地址（如 http://127.0.0.1:18080/api/monitor/script-metric）；
#                              不设则不上报，行为与 P5-02 完全一致
#   RAG_METRIC_TOKEN           【P5-03】上报用 JWT（管理员令牌，只从 env 读，不落盘）
#   RAG_OPERATOR               【P5-04】操作人（进指标标签，便于追溯；缺省用登录名/unknown）
#
# 退出码：0=成功；1=参数错误；2=Redis 不可用；3=命中数超过单次上限（请缩小前缀）
# =============================================================================
set -euo pipefail

SCRIPT_NAME="$(basename "$0")"
DEFAULT_PATTERN="${RAG_CACHE_LEGACY_PATTERN:-kb:rag:cache:*}"
CONTAINER="${RAG_CACHE_REDIS_CONTAINER:-rag-dev-redis}"
REDIS_HOST="${RAG_CACHE_REDIS_HOST:-127.0.0.1}"
REDIS_PORT="${RAG_CACHE_REDIS_PORT:-6379}"
REDIS_PASSWORD="${RAG_CACHE_REDIS_PASSWORD:-}"
# 【P5-04】操作人在参数解析之后再解析（--operator 会覆盖 RAG_OPERATOR）；
# 不能在这里就定值：脚本先解析环境变量、后解析命令行参数，提前赋值会让 --operator 失效。
METRIC_ENDPOINT="${RAG_METRIC_ENDPOINT:-}"
METRIC_TOKEN="${RAG_METRIC_TOKEN:-}"
RAG_OPERATOR="${RAG_OPERATOR:-}"

PATTERN="$DEFAULT_PATTERN"
EXECUTE=0
LIMIT=1000
SAMPLE_LIMIT=20

log() { printf '[P5-02 PURGE] %s\n' "$*"; }
die() { printf '[P5-02 PURGE][ERROR] %s\n' "$*" >&2; exit "${2:-1}"; }

# 【P5-03】把本次动作回报给后端指标端点。
# 为什么失败只告警：清理是运维的"目的"，指标上报只是"留痕"；
# 为了留痕失败就把已经删掉的 key 报成失败，会让操作人以为没删干净。
report_metric() {
    local mode="$1" outcome="$2" deleted="${3:-0}" matched="${4:-0}"
    [ -n "$METRIC_ENDPOINT" ] || return 0
    command -v curl >/dev/null 2>&1 || { printf '[P5-03 METRIC][WARN] 未安装 curl，跳过指标上报\n' >&2; return 0; }
    local body
    body=$(printf '{"metric":"app.rag.cache.legacy_purge_script","mode":"%s","outcome":"%s","operator":"%s","host":"%s","pattern":"%s","matched":%s,"deleted":%s}' \
        "$mode" "$outcome" "$OPERATOR" "$(hostname 2>/dev/null || echo unknown)" "$PATTERN" "$matched" "$deleted")
    local curl_args=(-s -o /dev/null -w '%{http_code}' -m 5 -X POST -H 'Content-Type: application/json' -d "$body" "$METRIC_ENDPOINT")
    if [ -n "$METRIC_TOKEN" ]; then
        curl_args=(-H "Authorization: Bearer $METRIC_TOKEN" "${curl_args[@]}")
    fi
    local code rc
    code=$(curl "${curl_args[@]}" 2>/dev/null); rc=$?
    # curl -w 在连接失败时已经打印 000，再用 || echo 000 会拼成 000000，故用退出码判定
    [ "$rc" -ne 0 ] && code=000
    if [ "$code" = "200" ]; then
        printf '[P5-03 METRIC] 已上报 | mode=%s | outcome=%s | matched=%s | deleted=%s\n' "$mode" "$outcome" "$matched" "$deleted"
    else
        printf '[P5-03 METRIC][WARN] 指标上报失败（HTTP %s），不影响清理结果\n' "$code" >&2
    fi
}

usage() {
    cat <<'USAGE'
用法：cache-legacy-purge.sh [--execute] [--pattern <glob>] [--limit <n>] [--help]

  --execute           真正删除（默认只 dry-run，不删任何 key）
  --pattern <glob>    覆盖扫描前缀（默认取 RAG_CACHE_LEGACY_PATTERN 或 kb:rag:cache:*）
  --limit <n>         单次最多处理多少个 key（默认 1000，上限 1000）
  --metric-endpoint <url>  【P5-03】把本次动作上报给后端指标端点（默认不开启）
  --metric-token <jwt>     【P5-03】上报令牌（也可用 env RAG_METRIC_TOKEN）
  --operator <name>        【P5-04】操作人（也可用 env RAG_OPERATOR，默认取当前登录名）
  --help              显示本帮助

安全约束：
  * 前缀过宽（kb:* / * / kb:rag:*）会被拒绝，必须显式写更窄的前缀；
  * 超过 --limit 时以退出码 3 结束，要求用 --pattern 分批；
  * 删除动作不会出现在 dry-run 里——dry-run 只读。
USAGE
}

while [ $# -gt 0 ]; do
    case "$1" in
        --execute) EXECUTE=1 ;;
        --pattern) shift; [ $# -gt 0 ] || die "--pattern 缺少参数"; PATTERN="$1" ;;
        --limit) shift; [ $# -gt 0 ] || die "--limit 缺少参数"; LIMIT="$1" ;;
        --metric-endpoint) shift; [ $# -gt 0 ] || die "--metric-endpoint 缺少参数"; METRIC_ENDPOINT="$1" ;;
        --metric-token) shift; [ $# -gt 0 ] || die "--metric-token 缺少参数"; METRIC_TOKEN="$1" ;;
        --operator) shift; [ $# -gt 0 ] || die "--operator 缺少参数"; RAG_OPERATOR="$1" ;;
        --help|-h) usage; exit 0 ;;
        *) usage; die "未知参数：$1" ;;
    esac
    shift
done

# 【P5-04】--operator > RAG_OPERATOR > SUDO_USER > USER：SUDO_USER 只能说明"谁的 shell"，说明不了"谁操作"
OPERATOR="${RAG_OPERATOR:-${SUDO_USER:-${USER:-unknown}}}"

case "$LIMIT" in
    ''|*[!0-9]*) die "--limit 必须是正整数" ;;
esac
[ "$LIMIT" -gt 0 ] || die "--limit 必须大于 0"
if [ "$LIMIT" -gt 1000 ]; then
    log "单次上限 1000，已把 --limit=$LIMIT 收敛为 1000"
    LIMIT=1000
fi

# 防止一条命令清空整个实例：过宽前缀必须显式收窄
case "$PATTERN" in
    '*'|'kb:*'|'kb:rag:*'|'kb:rag:cache:*'|'kb:rag:cache:layer:*')
        if [ "$EXECUTE" -eq 1 ]; then
            die "前缀 $PATTERN 过宽，--execute 下必须显式给出更窄的前缀（例如 kb:rag:cache:legacy:*）" 1
        fi
        ;;
esac

# ---- 选择 redis-cli 通道：本地优先，否则 docker exec（连接信息仍从 env 读） ----
CLI_LOCAL=""
if [ -n "${RAG_CACHE_REDIS_CLI:-}" ] && [ -x "${RAG_CACHE_REDIS_CLI}" ]; then
    CLI_LOCAL="$RAG_CACHE_REDIS_CLI"
elif command -v redis-cli >/dev/null 2>&1; then
    CLI_LOCAL="$(command -v redis-cli)"
fi

redis_run() {
    if [ -n "$CLI_LOCAL" ]; then
        if [ -n "$REDIS_PASSWORD" ]; then
            "$CLI_LOCAL" -h "$REDIS_HOST" -p "$REDIS_PORT" -a "$REDIS_PASSWORD" --no-auth-warning "$@"
        else
            "$CLI_LOCAL" -h "$REDIS_HOST" -p "$REDIS_PORT" "$@"
        fi
    else
        command -v docker >/dev/null 2>&1 || die "既没有 redis-cli 也没有 docker，无法连接 Redis" 2
        if [ -n "$REDIS_PASSWORD" ]; then
            docker exec -i "$CONTAINER" redis-cli --no-auth-warning -a "$REDIS_PASSWORD" "$@"
        else
            docker exec -i "$CONTAINER" redis-cli "$@"
        fi
    fi
}

if ! redis_run PING 2>/dev/null | grep -q PONG; then
    die "Redis 不可用（容器=$CONTAINER）——先起隔离栈或设置 RAG_CACHE_REDIS_CLI/PASSWORD" 2
fi

log "模式=$([ "$EXECUTE" -eq 1 ] && echo execute || echo dry-run) | 前缀=$PATTERN | 上限=$LIMIT | 操作人=$OPERATOR"

# ---- SCAN 收集 key（绝不用 KEYS）----
KEYS_FILE="$(mktemp)"
trap 'rm -f "$KEYS_FILE"' EXIT

CURSOR=0
MATCHED=0
OVER_LIMIT=0
while :; do
    # shellcheck disable=SC2086
    OUT="$(redis_run SCAN "$CURSOR" MATCH "$PATTERN" COUNT 500)"
    CURSOR="$(printf '%s\n' "$OUT" | head -n1)"
    printf '%s\n' "$OUT" | tail -n +2 | while IFS= read -r key; do
        [ -n "$key" ] && printf '%s\n' "$key"
    done >> "$KEYS_FILE"
    MATCHED="$(wc -l < "$KEYS_FILE" | tr -d ' ')"
    if [ "$MATCHED" -ge "$LIMIT" ]; then
        OVER_LIMIT=1
        break
    fi
    [ "$CURSOR" = "0" ] && break
done

log "扫描命中 $MATCHED 个 key"
if [ "$MATCHED" -eq 0 ]; then
    log "没有匹配的 key，无需处理"
    report_metric "$([ "$EXECUTE" -eq 1 ] && echo execute || echo dryrun)" success 0 0
    exit 0
fi

MATCHED="$(wc -l < "$KEYS_FILE" | tr -d ' ')"
if [ "$EXECUTE" -eq 0 ]; then
    log "样例（最多 $SAMPLE_LIMIT 条）："
    head -n "$SAMPLE_LIMIT" "$KEYS_FILE" | sed 's/^/  - /'
    log "dry-run 结束：未删除任何 key。确认无误后加 --execute 执行删除"
    report_metric dryrun success 0 "$MATCHED"
    exit 0
fi

if [ "$OVER_LIMIT" -eq 1 ]; then
    report_metric execute fail 0 "$MATCHED"
    die "命中数达到单次上限 $LIMIT，未执行删除。请用 --pattern 缩小前缀分批处理" 3
fi

# ---- 批量删除（每批 100，避免单条命令过长）----
DELETED=0
BATCH_FILE="$(mktemp)"
trap 'rm -f "$KEYS_FILE" "$BATCH_FILE"' EXIT
split -l 100 "$KEYS_FILE" "${BATCH_FILE}.part." 2>/dev/null || true
for part in "${BATCH_FILE}".part.*; do
    [ -e "$part" ] || continue
    # shellcheck disable=SC2046
    count="$(redis_run DEL $(tr '\n' ' ' < "$part"))"
    DELETED=$((DELETED + count))
    rm -f "$part"
done

log "删除完成 | 前缀=$PATTERN | 命中=$MATCHED | 实际删除=$DELETED | 操作人=$OPERATOR"
report_metric execute success "$DELETED" "$MATCHED"
log "提示：残留的分层缓存索引（ZSet）由 LRU/TTL 自然收敛；如需一并回收，可对 kb:rag:cache:layer:idx* 单独执行本脚本"
