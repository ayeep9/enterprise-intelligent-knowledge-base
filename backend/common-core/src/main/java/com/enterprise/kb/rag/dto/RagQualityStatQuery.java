package com.enterprise.kb.rag.dto;

import lombok.Getter;
import lombok.Setter;
import org.springframework.format.annotation.DateTimeFormat;

import java.time.LocalDateTime;

/**
 * 【P3-10】检索质量统计查询入参。
 *
 * <p><b>时间范围是强制口径</b>：两个字段都可以不传（服务层补默认"最近 7 天"），
 * 但服务层解析后**一定**会把非空区间传给 SQL —— 聚合查询永远带时间条件，
 * 不存在"无时间条件全表聚合"的调用路径。</p>
 *
 * <p>与 P3-08/P3-09 的查询 DTO 同一约定：只做绑定，规则（区间倒置、超 90 天）在 Service 内显式校验，
 * 统一返回 10001，避免 {@code @ModelAttribute} 绑定校验异常落到全局处理器的盲区。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
public class RagQualityStatQuery {

    /** 统计起始时间（含），格式 {@code yyyy-MM-dd HH:mm:ss}；不传=最近 7 天 */
    @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime startTime;

    /** 统计结束时间（含），格式 {@code yyyy-MM-dd HH:mm:ss}；不传=当前时间 */
    @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime endTime;
}
