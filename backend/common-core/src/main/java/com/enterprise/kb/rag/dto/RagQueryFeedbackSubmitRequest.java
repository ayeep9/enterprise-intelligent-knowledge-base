package com.enterprise.kb.rag.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

/**
 * 【P3-09】反馈提交入参（提交与更新共用：同一条检索历史重复提交即为更新）。
 *
 * <p>校验由 {@code @Valid} 触发，失败统一返回 10001；Service 层再做一次枚举归一与长度截断兜底
 * （防止绕过接口的内部调用把超长文本写进库）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
public class RagQueryFeedbackSubmitRequest {

    /** 关联的检索历史ID（必须属于当前登录用户，否则 30020） */
    @NotNull(message = "检索历史ID不能为空")
    @Positive(message = "检索历史ID必须为正整数")
    private Long queryHistoryId;

    /** 反馈类型：like=点赞 / dislike=点踩 */
    @Pattern(regexp = "like|dislike", message = "反馈类型仅支持 like（点赞）或 dislike（点踩）")
    private String feedbackType;

    /** 文字反馈（可选；点踩时建议填写，最长 500 字符） */
    @Size(max = 500, message = "反馈评语最长 500 个字符")
    private String feedbackComment;
}
