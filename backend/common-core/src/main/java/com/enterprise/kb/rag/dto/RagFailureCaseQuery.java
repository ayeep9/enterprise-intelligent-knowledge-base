package com.enterprise.kb.rag.dto;

import lombok.Getter;
import lombok.Setter;
import org.springframework.format.annotation.DateTimeFormat;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 【P3-11】失败案例挖掘查询入参（分页预览与 CSV 导出共用）。
 *
 * <p><b>时间范围是强制口径</b>：两个字段都可以不传（服务层补默认"最近 7 天"），
 * 但解析后**一定**把非空区间传给 SQL；含首尾最多 90 天，超出直接拒绝。</p>
 *
 * <p>与 P3-08~P3-10 的查询 DTO 同一约定：只做绑定，规则在 Service 内显式校验并统一返回 10001
 * （查询参数走 {@code @ModelAttribute} 绑定，Bean Validation 失败抛的是 BindException，
 * 全局异常处理器不覆盖该分支）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
public class RagFailureCaseQuery {

    /** 检索时间起（含），格式 {@code yyyy-MM-dd HH:mm:ss}；不传=最近 7 天 */
    @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime startTime;

    /** 检索时间止（含），格式 {@code yyyy-MM-dd HH:mm:ss}；不传=当前时间 */
    @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime endTime;

    /** 知识库多选（可空=全部；非管理员会自动与本账号可读范围求交集） */
    private List<Long> kbIds;

    /** 检索状态筛选：{@code fail} / {@code partial_fail}（空=全部） */
    private String status;

    /** 反馈类型筛选：{@code like} / {@code dislike}（空=全部） */
    private String feedbackType;

    /**
     * 【P3-12】标签多选筛选（可空=不限；编码见 {@code RagCaseLabel}）。
     *
     * <p><b>语义是"任一命中"（OR）</b>：勾选"无召回 + 用户点踩"返回两类案例的并集。
     * 接收多个同名查询参数（{@code labels=a&labels=b}），也兼容逗号分隔的单参数。</p>
     */
    private List<String> labels;

    /** query 关键词（模糊匹配；服务层做通配符转义与长度限制） */
    private String keyword;

    /** 页码（从 1 开始） */
    private Long current = 1L;

    /** 每页条数（1~100） */
    private Long size = 10L;
}
