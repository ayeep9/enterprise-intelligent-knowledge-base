package com.enterprise.kb.rag.dto;

import lombok.Getter;
import lombok.Setter;
import org.springframework.format.annotation.DateTimeFormat;

import java.time.LocalDateTime;

/**
 * 【P3-09】管理端反馈分页查询入参。
 *
 * <p>与 P3-08 的查询 DTO 同一约定：只做绑定，规则在 Service 内显式校验并统一返回 10001
 * （查询参数走 {@code @ModelAttribute} 绑定，Bean Validation 失败抛的是 BindException，
 * 全局异常处理器不覆盖该分支）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
public class RagQueryFeedbackQuery {

    /** 提交时间起（含），格式 {@code yyyy-MM-dd HH:mm:ss} */
    @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime startTime;

    /** 提交时间止（含），格式 {@code yyyy-MM-dd HH:mm:ss} */
    @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime endTime;

    /** 反馈类型筛选：like / dislike（可空=全部） */
    private String feedbackType;

    /** 页码（从 1 开始） */
    private Long current = 1L;

    /** 每页条数（1~100） */
    private Long size = 10L;
}
