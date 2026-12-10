package com.enterprise.kb.rag.dto;

import lombok.Getter;
import lombok.Setter;
import org.springframework.format.annotation.DateTimeFormat;

import java.time.LocalDateTime;

/**
 * 【P3-08】检索历史分页查询入参。
 *
 * <p><b>为什么校验放在 Service 而不是 Bean Validation 注解</b>：查询参数以
 * {@code @ModelAttribute} 方式绑定，绑定期的校验失败抛的是 {@code BindException}，
 * 全局异常处理器只覆盖了 {@code @RequestBody}（{@code MethodArgumentNotValidException}）
 * 与方法参数（{@code ConstraintViolationException}）两条路径，会漏成系统错误码。
 * 因此本 DTO 只做绑定，所有规则在 {@code RagQueryHistoryService} 内显式校验并统一返回 10001，
 * 既保证错误码一致，也让校验规则可以脱离 Spring 直接单测。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
public class RagQueryHistoryQuery {

    /** 创建时间起（含），格式 {@code yyyy-MM-dd HH:mm:ss} */
    @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime startTime;

    /** 创建时间止（含），格式 {@code yyyy-MM-dd HH:mm:ss} */
    @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime endTime;

    /** 知识库ID筛选（可空：命中该知识库的检索记录） */
    private Long kbId;

    /** 【P4-03】会话ID筛选（可空；会话卡片展开时按会话回查） */
    private String sessionId;

    /**
     * 是否查看全部用户（仅管理员生效；非管理员传 true 会被忽略，强制只看自己）。
     */
    private Boolean allUsers;

    /** 页码（从 1 开始） */
    private Long current = 1L;

    /** 每页条数（1~100） */
    private Long size = 10L;
}
