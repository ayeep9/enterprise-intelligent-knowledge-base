package com.enterprise.kb.rag.label;

import java.util.ArrayList;
import java.util.List;

/**
 * 【P3-12】RAG 失败案例自动标签枚举（<b>纯元数据</b>，不参与检索/写入业务逻辑）。
 *
 * <p>标签只在两处生效：</p>
 * <ul>
 *     <li><b>写入侧</b>（{@code RagQueryHistoryService#build}）：检索完成后按 {@link RagCaseLabelResolver}
 *         的规则把标签序列化进 {@code kb_rag_query_history.extra_json} 的 {@code case_labels} 数组；</li>
 *     <li><b>读取侧</b>（{@code RagFailureCaseService}）：直接读 {@code extra_json} 里的标签，
 *         并把 {@link #USER_DISLIKE} 由 {@code kb_rag_query_feedback.feedback_type='dislike'} 派生出来。</li>
 * </ul>
 *
 * <p><b>为什么 {@link #USER_DISLIKE} 不落库</b>：点踩可以在检索历史写入<b>之后任意时刻</b>发生（P3-09 允许随时提交/修改反馈），
 * 若把它固化进 extra_json，就会出现"先落库无标签、后点踩却查不到"的不一致；而从反馈表派生则天然与事实同步，
 * 也不会产生第二份需要维护的真相。</p>
 *
 * <p><b>标签编码即对外契约</b>：{@link #getCode()} 是筛选参数与导出文件里的字面量，一经发布不允许改名
 * （只能新增），否则历史数据里的标签会失去含义。</p>
 *
 * @author 企业智能知识库项目组
 */
public enum RagCaseLabel {

    /**
     * 无召回：向量召回候选数为 0 —— 知识库里根本没有相关分片（多为文档未入库/切片为空/知识库为空）。
     */
    NO_CHUNK_RETRIEVED("no_chunk_retrieved", "无召回",
            "向量召回候选数为 0，最终上下文为空"),

    /**
     * 重排全过滤：有召回候选，但最终上下文为空，且<b>没有</b>权限剔除 —— 说明是相似度阈值/重排规则把候选全过滤了。
     */
    RERANK_ALL_FILTERED("rerank_all_filtered", "重排全过滤",
            "有召回候选但最终上下文为空（相似度阈值或重排规则过滤）"),

    /**
     * 查询过长：原始查询文本超过落库上限（999 字符）而被截断，往往是粘贴了整段文档。
     */
    QUERY_TOO_LONG("query_too_long", "查询过长",
            "原始查询超过 999 字符，落库时已截断"),

    /**
     * 权限拦截：召回分片里至少有 1 条被知识库权限兜底剔除（含 P3-07 并行分库召回后的合并过滤）。
     */
    KB_PERMISSION_DENY("kb_permission_deny", "权限拦截",
            "召回分片被知识库权限兜底剔除至少 1 条"),

    /**
     * 用户点踩：该检索记录存在 {@code feedback_type='dislike'} 的反馈（<b>读取时派生，不落库</b>）。
     */
    USER_DISLIKE("user_dislike", "用户点踩",
            "该检索记录的用户反馈为点踩");

    private final String code;
    private final String label;
    private final String description;

    RagCaseLabel(String code, String label, String description) {
        this.code = code;
        this.label = label;
        this.description = description;
    }

    /**
     * @return 标签编码（对外契约，如 {@code no_chunk_retrieved}）
     */
    public String getCode() {
        return code;
    }

    /**
     * @return 中文短名（前端标签列/多选框展示用）
     */
    public String getLabel() {
        return label;
    }

    /**
     * @return 规则说明（前端悬浮提示/文档用）
     */
    public String getDescription() {
        return description;
    }

    /**
     * 按编码解析标签（大小写敏感，与落库/字符串筛选口径一致）。
     *
     * @param code 标签编码，可空
     * @return 匹配的标签；不认识或为空时返回 {@code null}（调用方决定是忽略还是报参数错误）
     */
    public static RagCaseLabel fromCode(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        String trimmed = code.trim();
        for (RagCaseLabel item : values()) {
            if (item.code.equals(trimmed)) {
                return item;
            }
        }
        return null;
    }

    /**
     * 批量解析标签编码，遇到不认识的编码<b>跳过</b>（不抛异常）。
     *
     * <p>读取侧用它解析 {@code extra_json}：历史数据可能带有已被下线/手工写入的编码，
     * 读取时应当降级为"少显示一个标签"，而不是让整条案例查不出来。</p>
     *
     * @param codes 标签编码集合，可空
     * @return 已识别的标签（保持入参顺序、已去重）
     */
    public static List<RagCaseLabel> fromCodes(List<String> codes) {
        List<RagCaseLabel> result = new ArrayList<>();
        if (codes == null) {
            return result;
        }
        for (String code : codes) {
            RagCaseLabel item = fromCode(code);
            if (item != null && !result.contains(item)) {
                result.add(item);
            }
        }
        return result;
    }

    /**
     * @return 全部标签编码（按枚举声明顺序）
     */
    public static List<String> allCodes() {
        List<String> codes = new ArrayList<>(values().length);
        for (RagCaseLabel item : values()) {
            codes.add(item.code);
        }
        return codes;
    }
}
