#!/usr/bin/env bash
# =============================================================================
# 【P4-06】旧检索配置前缀审计（只读，绝不修改任何文件）
#
# 背景：P4-01 引入 app.rag.retrieval.*，P3-16 的 kb.rag.hybrid.* 与更早的
#       kb.retrieval.* 仍由兼容层兜底。运维需要先看清"到底还有哪些旧键"，再决定何时删。
#       本脚本只扫描 + 统计 + 输出清单，不写回任何配置。
#
# 为什么不能简单 grep 前缀：本项目 yml 大量使用嵌套块写法（app: → rag: → retrieval:），
# 键在文件里并不会出现完整的点分路径。因此脚本按缩进栈还原出真实点分路径后再比对，
# 这样 application.yml 与各 profile 的嵌套写法都能识别。
#
# 用法：
#   bash scripts/config-audit-legacy-rag.sh                # 默认扫描 backend/app-boot/src/main/resources
#   bash scripts/config-audit-legacy-rag.sh --active-only  # 忽略注释样例，只看真正生效的键
#   bash scripts/config-audit-legacy-rag.sh --json         # 机器可读（接 CI / 看板）
#   bash scripts/config-audit-legacy-rag.sh --fail-on-found  # 发现生效旧键即 exit 1（CI 卡口）
#   bash scripts/config-audit-legacy-rag.sh --dir <目录>
#   bash scripts/config-audit-legacy-rag.sh --nacos        # 预留：Nacos OpenAPI 审计分支
#
# 退出码：0 = 审计完成；1 = --fail-on-found 且存在生效旧键；2 = 参数/环境错误
# =============================================================================
set -uo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SCAN_DIR="$ROOT_DIR/backend/app-boot/src/main/resources"
ACTIVE_ONLY=0
JSON=0
FAIL_ON_FOUND=0
USE_NACOS=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --dir) SCAN_DIR="$2"; shift 2 ;;
    --active-only) ACTIVE_ONLY=1; shift ;;
    --json) JSON=1; shift ;;
    --fail-on-found) FAIL_ON_FOUND=1; shift ;;
    --nacos) USE_NACOS=1; shift ;;
    -h|--help) sed -n '2,26p' "${BASH_SOURCE[0]}"; exit 0 ;;
    *) echo "未知参数：$1（--help 查看用法）" >&2; exit 2 ;;
  esac
done

if [[ ! -d "$SCAN_DIR" ]]; then
  echo "扫描目录不存在：$SCAN_DIR" >&2
  exit 2
fi

# ----------------------------------------------------------------------------
# 预留分支：Nacos 配置中心审计（当前默认不启用）
#   项目线上默认仍运行在本地 yaml 模式（见 README P4-06 风险边界），因此默认不访问网络。
#   切到 Nacos 托管配置后，若要审计托管 center 的旧键，需要：
#     1) 从环境变量读取 KB_RAG_NACOS_SERVER_ADDR / KB_RAG_NACOS_DATA_ID / GROUP
#     2) GET {addr}/nacos/v1/cs/configs?dataId=...&group=... 拉取托管配置正文
#     3) 用与本脚本一致的"缩进栈还原点分路径"规则统计
#   注意：Nacos 3.x 即便关闭鉴权也需要 accessToken；凭据只从环境变量读，禁止硬编码。
# ----------------------------------------------------------------------------
if [[ "$USE_NACOS" -eq 1 ]]; then
  echo "Nacos 审计分支尚未启用（本项目当前运行在本地 yaml 模式）。" >&2
  echo "如需启用，按脚本内注释实现 OpenAPI 拉取；本轮只审计本地文件。" >&2
  exit 2
fi

TMP_LIST="$(mktemp)"
trap 'rm -f "$TMP_LIST"' EXIT

# 核心扫描：awk 维护缩进栈，还原点分路径
scan_file() {
  awk -v active_only="$ACTIVE_ONLY" -v rel="$1" '
    function ltrim(s) { sub(/^[ \t]+/, "", s); return s }
    function rtrim(s) { sub(/[ \t\r]+$/, "", s); return s }
    BEGIN { depth = 0 }
    {
      line = $0
      sub(/\r$/, "", line)
      if (line ~ /^[ \t]*$/) next

      raw = line
      match(raw, /^[ \t]*/)
      indent = RLENGTH
      body = ltrim(raw)
      kind = "active"
      if (body ~ /^#/) {
        kind = "commented"
        body = ltrim(substr(body, 2))
      }
      if (body == "") next
      # 列表项不参与路径还原（本项目检索配置不使用列表式键）
      if (body ~ /^-/) next

      # 键必须是"无空格的标识符"，否则是散文注释（如"# kb.rag.hybrid 是 P3-16 的..."）
      if (body !~ /^[A-Za-z0-9_.-]+[ \t]*:/) next
      key = body
      sub(/[ \t]*:.*$/, "", key)
      value = ""
      if (body ~ /:/) {
        value = rtrim(ltrim(substr(body, index(body, ":") + 1)))
      }

      # 回退到同层或更浅层
      while (depth > 0 && stack_ind[depth] >= indent) depth--

      full = ""
      for (i = 1; i <= depth; i++) full = full stack_key[i] "."
      full = full key

      is_parent = (value == "")
      if (is_parent && kind == "active") {
        depth++
        stack_ind[depth] = indent
        stack_key[depth] = key
      }

      # 命中规则：只统计"前缀之下的真实配置项"（叶子/子键）。
      # 不统计 kb / kb.rag / kb.rag.hybrid 这类父节点——它们只是命名空间，
      # 把它们算进去会让"还剩多少键没迁"这个数字虚高十几倍。
      n = split("kb.rag.hybrid. kb.retrieval.", prefixes, " ")
      for (p = 1; p <= n; p++) {
        # length 判断排除前缀块自身（kb.rag.hybrid 只是块头，不是配置项）
        if (index(full ".", prefixes[p]) == 1 && length(full) > length(prefixes[p])) {
          if (kind == "commented" && active_only == 1) break
          printf "%s\t%d\t%s\t%s\t%s\n", rel, NR, kind, full, value
          break
        }
      }
    }
  ' "$1"
}

found_total=0
while IFS= read -r -d '' file; do
  scan_file "${file#$ROOT_DIR/}" < "$file" >> "$TMP_LIST"
done < <(find "$SCAN_DIR" -maxdepth 1 -type f -name '*.yml' -print0 | sort -z)

found_total=$(wc -l < "$TMP_LIST" | tr -d ' ')
found_total=${found_total:-0}
active_count=$(awk -F'\t' '$3=="active"' "$TMP_LIST" | wc -l | tr -d ' ')
commented_count=$(awk -F'\t' '$3=="commented"' "$TMP_LIST" | wc -l | tr -d ' ')
active_count=${active_count:-0}
commented_count=${commented_count:-0}

if [[ "$JSON" -eq 1 ]]; then
  python - "$SCAN_DIR" "$active_count" "$commented_count" "$found_total" "$TMP_LIST" <<'PY'
import json, sys
scan_dir, active, commented, total, list_path = sys.argv[1:6]
items = []
with open(list_path, encoding='utf-8') as fh:
    for line in fh:
        parts = line.rstrip('\n').split('\t')
        if len(parts) < 5:
            continue
        items.append({"file": parts[0], "line": int(parts[1]), "kind": parts[2],
                      "key": parts[3], "value": parts[4]})
print(json.dumps({
    "scanDir": scan_dir,
    "legacyPrefixes": ["kb.rag.hybrid.", "kb.retrieval."],
    "activeCount": int(active),
    "commentedCount": int(commented),
    "totalCount": int(total),
    "items": items,
}, ensure_ascii=False, indent=2))
PY
else
  echo "== 旧检索配置前缀审计（只读） =="
  echo "扫描目录：$SCAN_DIR"
  echo "旧前缀：kb.rag.hybrid.* / kb.retrieval.*"
  echo
  if [[ "$found_total" -eq 0 ]]; then
    echo "未发现旧前缀配置项。"
  else
    while IFS=$'\t' read -r rel lineno kind key value; do
      printf '  %-44s :%-5s %-9s %s = %s\n' "$rel" "$lineno" "$kind" "$key" "$value"
    done < "$TMP_LIST"
    echo
    echo "生效中：$active_count 项；注释样例：$commented_count 项；合计：$found_total 项"
    echo "提示：生效中的旧键会在启动日志里逐条以 【P4-04 RETRIEVAL-CONFIG】 WARN 出现；"
    echo "      迁移顺序：审计 → 改到 app.rag.retrieval.* → 确认 WARN 消失 → 再删旧键。"
    echo "      数量可在指标 app_rag_legacy_config_count_value 上持续观察。"
  fi
fi

if [[ "$FAIL_ON_FOUND" -eq 1 && "$active_count" -gt 0 ]]; then
  echo "CI 卡口：仍存在 $active_count 项生效中的旧配置键。" >&2
  exit 1
fi

exit 0
