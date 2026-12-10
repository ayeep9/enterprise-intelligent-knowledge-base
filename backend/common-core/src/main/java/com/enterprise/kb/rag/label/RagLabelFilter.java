package com.enterprise.kb.rag.label;

import java.util.ArrayList;
import java.util.List;

/**
 * 【P3-12】标签筛选条件（供 {@code RagFailureCaseMapper} 拼 SQL 用）。
 *
 * <p>把"用户勾选的标签"翻译成两类 SQL 条件：</p>
 * <ul>
 *     <li>{@link #getLabelsJson()}：落库标签（4 个）拼成的 JSON 数组字面量，
 *         由 Mapper 用 {@code JSON_TYPE(...)='ARRAY' AND JSON_OVERLAPS(extra_json-&gt;'$.case_labels', ?)}
 *         一次判定"任一命中"；</li>
 *     <li>{@link #isIncludeDislike()}：{@code user_dislike} 是<b>派生标签</b>，对应
 *         {@code f.feedback_type = 'dislike'}，不能走 extra_json。</li>
 * </ul>
 *
 * <p><b>为什么用 JSON_OVERLAPS 而不是 JSON_CONTAINS</b>：多选语义是"任一命中"（OR），
 * 而 {@code JSON_CONTAINS(target, candidate)} 是<b>子集</b>语义（candidate 的每个元素都要在 target 里），
 * 拿数组当 candidate 就变成了 AND —— 勾两个标签反而查不到任何数据。
 * 本机 MySQL 8.0.28 实测：{@code JSON_OVERLAPS('["a","b"]','["a","c"]')=1}、
 * {@code JSON_OVERLAPS('["b"]','["a","c"]')=0}、{@code JSON_OVERLAPS(NULL,'["a"]')=NULL}（不报错）。</p>
 *
 * <p>该对象<b>不可变</b>：条件一旦拼好就不再变化，避免 Mapper 执行期间被并发改写。</p>
 *
 * @author 企业智能知识库项目组
 */
public final class RagLabelFilter {

    /**
     * 空的筛选（不加任何标签条件）。
     */
    private static final RagLabelFilter NONE = new RagLabelFilter(null, false);

    private final String labelsJson;
    private final boolean includeDislike;

    private RagLabelFilter(String labelsJson, boolean includeDislike) {
        this.labelsJson = labelsJson;
        this.includeDislike = includeDislike;
    }

    /**
     * @return 不加标签条件（等价于"不限标签"）
     */
    public static RagLabelFilter none() {
        return NONE;
    }

    /**
     * 由标签列表构造筛选条件。
     *
     * @param labels 已校验过的标签（可空）
     * @return 筛选条件；空列表返回 {@link #none()}
     */
    public static RagLabelFilter of(List<RagCaseLabel> labels) {
        if (labels == null || labels.isEmpty()) {
            return NONE;
        }
        List<String> storedCodes = new ArrayList<>(labels.size());
        boolean dislike = false;
        for (RagCaseLabel label : labels) {
            if (label == null) {
                continue;
            }
            if (label == RagCaseLabel.USER_DISLIKE) {
                dislike = true;
            } else if (!storedCodes.contains(label.getCode())) {
                storedCodes.add(label.getCode());
            }
        }
        return new RagLabelFilter(buildJsonArray(storedCodes), dislike);
    }

    /**
     * 拼 JSON 数组字面量（{@code ["a","b"]}）。
     *
     * <p>标签编码来自枚举白名单（{@code [a-z0-9_]}），本不需要转义；
     * 这里仍显式处理 {@code "} 与 {@code \}，保证"将来若新增非常规编码"也不会拼出非法 JSON。</p>
     *
     * @param codes 标签编码
     * @return JSON 数组字符串；无编码返回 {@code null}
     */
    private static String buildJsonArray(List<String> codes) {
        if (codes.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder(codes.size() * 24).append('[');
        for (int i = 0; i < codes.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('"').append(codes.get(i).replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        }
        return sb.append(']').toString();
    }

    /**
     * @return 落库标签的 JSON 数组字面量（如 {@code ["no_chunk_retrieved"]}）；只勾了点踩时为 {@code null}
     */
    public String getLabelsJson() {
        return labelsJson;
    }

    /**
     * @return 是否需要叠加 {@code f.feedback_type = 'dislike'} 条件
     */
    public boolean isIncludeDislike() {
        return includeDislike;
    }

    /**
     * @return 是否没有任何条件（此时 Mapper 不应输出标签片段）
     */
    public boolean isEmpty() {
        return labelsJson == null && !includeDislike;
    }
}
