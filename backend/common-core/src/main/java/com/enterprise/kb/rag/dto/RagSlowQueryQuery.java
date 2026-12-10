package com.enterprise.kb.rag.dto;

import lombok.Getter;
import lombok.Setter;
import org.springframework.format.annotation.DateTimeFormat;

import java.time.LocalDateTime;

/**
 * 【P3-14】慢查询统计查询条件。
 *
 * <p>数据源是进程内环形缓冲（最近 1024 条采样），因此时间范围只用于<b>在已有采样里筛选</b>，
 * 不代表可以回溯任意历史区间——历史趋势请走 Prometheus。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
public class RagSlowQueryQuery {

    /** 起始时间（含），默认取结束时间往前 5 分钟 */
    @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime startTime;

    /** 结束时间（含），默认当前时间 */
    @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime endTime;

    /** 只看某个知识库（非管理员越权会被拒绝） */
    private Long kbId;

    /** 只看慢查询：true=仅慢 / false=仅非慢 / null=全部 */
    private Boolean slowOnly;

    /** 只看某种缓存结果：hit / miss / skip（非法值按"不过滤"处理） */
    private String cacheHit;

    /** TopN 条数（默认取 kb.rag.slow.top-n，上限 50） */
    private Integer topN;
}
