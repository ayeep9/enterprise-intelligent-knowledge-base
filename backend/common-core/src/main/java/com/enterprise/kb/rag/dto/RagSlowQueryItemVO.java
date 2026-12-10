package com.enterprise.kb.rag.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 【P3-14】慢查询明细（TopN 用）。
 *
 * <p>字段与结构化日志一一对应：{@code traceId} 可用来在日志里反查同一次请求的完整链路。
 * 查询文本已按 {@code kb.rag.slow.query-max-length} 截断，不返回任何分片正文。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RagSlowQueryItemVO {

    /** 链路ID */
    private String traceId;

    /** 查询文本（已截断） */
    private String queryText;

    /** 主知识库ID */
    private Long kbId;

    /** 涉及的知识库ID */
    private List<Long> kbIds;

    /** 总耗时（毫秒） */
    private long elapsedMs;

    /** 缓存结果：hit / miss / skip */
    private String cacheHit;

    /** 是否启用重排 */
    private Boolean rerankEnabled;

    /** 是否启用查询改写 */
    private Boolean rewriteEnabled;

    /** 是否慢查询 */
    private Boolean slow;

    /** 改写分段耗时 */
    private long rewriteMs;

    /** 缓存读分段耗时 */
    private long cacheMs;

    /** 向量召回分段耗时 */
    private long vectorMs;

    /** 权限过滤分段耗时 */
    private long permissionMs;

    /** 重排分段耗时 */
    private long rerankMs;

    /** 裁剪分段耗时 */
    private long truncateMs;

    /** 检索状态 */
    private String status;

    /** 采样时间 */
    private LocalDateTime timestamp;
}
