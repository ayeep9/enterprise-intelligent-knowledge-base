package com.enterprise.kb.rag.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import com.fasterxml.jackson.annotation.JsonIgnore;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 【P3-11】失败案例分页预览 VO。
 *
 * <p><b>脱敏口径</b>：只回传检索侧信息与用户评语——</p>
 * <ul>
 *     <li>{@code queryText}：用户检索的问题（不是文档正文）；</li>
 *     <li>{@code chunkSummary}：写入时就只存了 {@code chunkId/docId/kbId/score}，
 *         <b>不含分片正文</b>；</li>
 *     <li>不含用户ID、用户名、IP 等任何用户敏感信息；</li>
 *     <li>{@code kbIds/kbNames} 已按调用者的知识库权限过滤（非管理员看不到无权知识库的ID与名称）。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RagFailureCaseVO {

    /** 检索历史ID（案例ID） */
    private Long id;

    /** 用户检索的问题 */
    private String queryText;

    /**
     * 行内原始 {@code kb_ids} JSON（<b>仅内部使用</b>：用于解析与按权限裁剪）。
     *
     * <p>不参与 JSON 序列化，避免把数据库原始串漏给前端。</p>
     */
    @JsonIgnore
    private String kbIdsJson;

    /** 命中的知识库ID（已按权限过滤，与 kbNames 一一对应） */
    private List<Long> kbIds;

    /** 命中的知识库名称（与 kbIds 同序；已删除或无权时回退为 {@code 知识库 {id}}） */
    private List<String> kbNames;

    /** 检索状态：success / partial_fail / fail */
    private String status;

    /** 用户反馈类型：like / dislike / null（未反馈） */
    private String feedbackType;

    /** 用户评语（可空） */
    private String feedbackComment;

    /** 召回分片数量 */
    private Integer chunkCount;

    /** 召回分片摘要（只有ID与分数，无正文） */
    private String chunkSummary;

    /**
     * 【P3-12】行内原始 {@code extra_json}（<b>仅内部使用</b>：用于解析自动标签）。
     *
     * <p>不参与 JSON 序列化：对外只暴露已解析、已校验过的 {@link #labels}，
     * 避免把内部扩展字段的原始结构（可能含未来新增键）泄漏给前端。</p>
     */
    @JsonIgnore
    private String extraJson;

    /**
     * 【P3-12】自动标签编码列表（落库标签 ∪ 由反馈派生的 {@code user_dislike}）。
     *
     * <p>顺序与标签字典声明顺序一致，未识别的脏编码已被丢弃；无标签时为 {@code null}。</p>
     */
    private List<String> labels;

    /** 检索时间 */
    private LocalDateTime createTime;
}
