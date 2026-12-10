package com.enterprise.kb.rag.dto;

import com.enterprise.kb.rag.entity.KbRagQueryFeedback;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 【P3-09】反馈出参（本人反馈回显与管理端列表共用）。
 *
 * <p>{@code queryText} 来自与 {@code kb_rag_query_history} 的联表（检索历史已被用户删除时为空），
 * 其余字段全部来自反馈表；管理端列表靠它一次查完，不再逐条回查历史。</p>
 *
 * <p>同时具备无参构造 + setter：管理端分页用 MyBatis 直接映射（联表别名 → 驼峰），
 * 单条回显则用 {@link #of(KbRagQueryFeedback)} 构建。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RagQueryFeedbackResponse {

    /** 反馈ID */
    private Long id;

    /** 关联的检索历史ID */
    private Long queryHistoryId;

    /** 反馈提交人用户ID */
    private Long userId;

    /** 反馈类型：like / dislike */
    private String feedbackType;

    /** 文字反馈（可为空） */
    private String feedbackComment;

    /** 首次提交时间 */
    private LocalDateTime createTime;

    /** 最近更新时间 */
    private LocalDateTime updateTime;

    /** 关联检索历史的原始 query（联表带出；历史已被删除时为 null） */
    private String queryText;

    /**
     * 关联的检索历史是否仍然存在（供前端决定"跳转详情"是否可点）。
     *
     * <p>派生字段：不落库、不参与 MyBatis 映射，仅由序列化输出。</p>
     *
     * @return true=历史仍在（可跳转详情）
     */
    public boolean isHistoryAvailable() {
        return queryText != null;
    }

    /**
     * 由实体构建（单条回显，不带联表 query）。
     *
     * @param entity 反馈实体
     * @return 出参；entity 为 null 时返回 null
     */
    public static RagQueryFeedbackResponse of(KbRagQueryFeedback entity) {
        if (entity == null) {
            return null;
        }
        return RagQueryFeedbackResponse.builder()
                .id(entity.getId())
                .queryHistoryId(entity.getQueryHistoryId())
                .userId(entity.getUserId())
                .feedbackType(entity.getFeedbackType())
                .feedbackComment(entity.getFeedbackComment())
                .createTime(entity.getCreateTime())
                .updateTime(entity.getUpdateTime())
                .build();
    }
}
