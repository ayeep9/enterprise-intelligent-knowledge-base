package com.enterprise.kb.rag.metrics;

import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;

/**
 * 【P3-01】RAG 检索链路统计（监控看板"检索指标"模块）。
 *
 * <p><b>口径</b>：</p>
 * <ul>
 *     <li>{@code window*} 系列 = <b>近 {@code windowSeconds} 秒</b>（默认 300s = 5 分钟）滚动窗口；</li>
 *     <li>{@code total*} 系列 = 本进程启动以来的<b>累计值</b>（不跨重启，长期趋势看 Prometheus）；</li>
 *     <li>{@code qps} = 窗口内检索次数 / 窗口秒数；耗时均为毫秒。</li>
 * </ul>
 *
 * <p>本 DTO 是新建接口的返回体，<b>不影响既有问答检索接口的出入参</b>。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
public class RagRetrievalStatResponse {

    /** 窗口长度（秒） */
    private final int windowSeconds;

    /** 窗口内检索次数 */
    private final long windowRetrievalCount;

    /** 窗口 QPS */
    private final double qps;

    /** 窗口平均总耗时（ms） */
    private final double avgElapsedMs;

    /** 窗口最大总耗时（ms） */
    private final long maxElapsedMs;

    /** 窗口平均向量召回耗时（ms） */
    private final double avgVectorMs;

    /** 窗口平均重排耗时（ms） */
    private final double avgRerankMs;

    /** 窗口平均权限过滤耗时（ms） */
    private final double avgPermissionMs;

    /** 窗口内权限拦截次数 */
    private final long windowDeniedCount;

    /** 窗口内向量库异常次数 */
    private final long windowVectorErrorCount;

    /** 窗口内空结果次数（空库/无命中边界） */
    private final long windowEmptyCount;

    /** 窗口内召回分片总数 */
    private final long windowRecalledChunks;

    /** 窗口内被权限剔除分片总数 */
    private final long windowFilteredChunks;

    /** 窗口内最终进入 LLM 上下文的分片总数 */
    private final long windowContextChunks;

    /** 窗口内平均每次召回分片数 */
    private final double avgRecalledChunks;

    /** 窗口内平均每次上下文分片数 */
    private final double avgContextChunks;

    /** 累计检索次数 */
    private final long totalRetrievalCount;

    /** 累计权限拦截次数 */
    private final long totalDeniedCount;

    /** 累计向量库异常次数 */
    private final long totalVectorErrorCount;

    /** 累计召回分片数 */
    private final long totalRecalledChunks;

    /** 累计被权限剔除分片数 */
    private final long totalFilteredChunks;

    /** 累计上下文分片数 */
    private final long totalContextChunks;

    /** 【P3-02】窗口内缓存命中次数 */
    private final long windowCacheHit;

    /** 【P3-02】窗口内缓存未命中次数 */
    private final long windowCacheMiss;

    /** 【P3-02】窗口内缓存跳过次数（开关关闭 / 短 query） */
    private final long windowCacheSkip;

    /** 【P3-02】窗口缓存命中率（hit / (hit + miss)） */
    private final double cacheHitRate;

    /** 【P3-02】累计缓存命中次数 */
    private final long totalCacheHit;

    /** 【P3-02】累计缓存未命中次数 */
    private final long totalCacheMiss;

    /** 【P3-02】累计缓存跳过次数 */
    private final long totalCacheSkip;

    /** 【P3-02】累计缓存淘汰/失效次数（容量淘汰 + 内容指纹失效） */
    private final long totalCacheEvict;

    /** 【P3-06】窗口内向量调用成功次数 */
    private final long windowVectorSuccess;

    /** 【P3-06】窗口内向量调用重试次数 */
    private final long windowVectorRetry;

    /** 【P3-06】窗口内熔断快速失败次数 */
    private final long windowCircuitOpen;

    /** 【P3-06】窗口内向量调用失败次数 */
    private final long windowVectorFail;

    /** 【P3-06】窗口内向量调用失败率 */
    private final double vectorFailRate;

    /** 【P3-06】累计向量调用统计 */
    private final long totalVectorSuccess;
    private final long totalVectorFail;
    private final long totalVectorRetry;
    private final long totalCircuitOpen;

    /** 【P3-05】窗口内裁剪成功次数 */
    private final long windowTruncateSuccess;

    /** 【P3-05】窗口内裁剪失败次数（已降级透传） */
    private final long windowTruncateFail;

    /** 【P3-05】窗口内裁剪跳过次数 */
    private final long windowTruncateSkip;

    /** 【P3-05】窗口内裁剪平均保留 token 数 */
    private final double avgKeepTokens;

    /** 【P3-05】窗口内裁剪丢弃分片总数 */
    private final long windowDroppedChunks;

    /** 【P3-05】窗口内裁剪失败率 */
    private final double truncateFailRate;

    /** 【P3-05】累计裁剪成功/失败/跳过与丢弃分片数 */
    private final long totalTruncateSuccess;
    private final long totalTruncateFail;
    private final long totalTruncateSkip;
    private final long totalDroppedChunks;
    private final double totalAvgKeepTokens;

    /** 【P3-04】窗口内改写成功次数 */
    private final long windowRewriteSuccess;

    /** 【P3-04】窗口内改写失败次数（已降级） */
    private final long windowRewriteFail;

    /** 【P3-04】窗口内改写跳过次数 */
    private final long windowRewriteSkip;

    /** 【P3-04】窗口内改写平均耗时（ms） */
    private final double avgRewriteMs;

    /** 【P3-04】窗口内改写失败率 */
    private final double rewriteFailRate;

    /** 【P3-04】窗口内平均生成的查询条数（含降级时的原始 query） */
    private final double avgRewriteQueryCount;

    /** 【P3-04】累计改写成功/失败/跳过次数 */
    private final long totalRewriteSuccess;
    private final long totalRewriteFail;
    private final long totalRewriteSkip;

    /** 【P3-03】窗口内重排成功次数 */
    private final long windowRerankSuccess;

    /** 【P3-03】窗口内重排失败次数（已降级） */
    private final long windowRerankFail;

    /** 【P3-03】窗口内重排跳过次数 */
    private final long windowRerankSkip;

    /** 【P3-03】窗口内重排平均耗时（ms） */
    private final double avgRerankCallMs;

    /** 【P3-03】窗口内重排失败率 */
    private final double rerankFailRate;

    /** 【P3-03】累计重排成功/失败/跳过次数 */
    private final long totalRerankSuccess;

    /** 【P3-03】累计重排失败次数 */
    private final long totalRerankFail;

    /** 【P3-03】累计重排跳过次数 */
    private final long totalRerankSkip;

    /** 【P3-02】当前缓存条目数 */
    private final long cacheEntryCount;

    /** 【P3-07】窗口内多库并行检索总次数（success + partial_fail + fail） */
    private final long windowParallelTotal;

    /** 【P3-07】窗口内并行检索全部成功次数 */
    private final long windowParallelSuccess;

    /** 【P3-07】窗口内并行检索部分失败次数（部分知识库超时/异常，其余正常合并） */
    private final long windowParallelPartialFail;

    /** 【P3-07】窗口内并行检索全部失败次数 */
    private final long windowParallelFail;

    /** 【P3-07】窗口内并行子任务数（并行知识库数量累计） */
    private final long windowParallelTasks;

    /** 【P3-07】窗口内并行检索平均总耗时（ms） */
    private final double avgParallelMs;

    /** 【P3-07】窗口内 partial_fail 占比（partial_fail / 并行检索总次数） */
    private final double parallelPartialFailRate;

    /** 【P3-07】窗口内并行子任务超时次数 */
    private final long windowParallelTaskTimeout;

    /** 【P3-07】并行子任务耗时 P95（ms；进程内最近样本口径，看板打开即有数） */
    private final double parallelTaskP95Ms;

    /** 【P3-07】累计多库并行检索总次数（与 Prometheus 计数器同源） */
    private final long totalParallelTotal;

    /** 【P3-07】累计并行检索全部成功次数 */
    private final long totalParallelSuccess;

    /** 【P3-07】累计并行检索部分失败次数 */
    private final long totalParallelPartialFail;

    /** 【P3-07】累计并行检索全部失败次数 */
    private final long totalParallelFail;

    /** 【P3-07】累计 partial_fail 占比 */
    private final double totalParallelPartialFailRate;

    /** 【P3-07】累计并行子任务超时次数（kb_rag_parallel_task_timeout_total 汇总） */
    private final long totalParallelTaskTimeout;

    /** 最近一次检索时间（无检索时为 null） */
    private final LocalDateTime lastRetrievalTime;

    /** 已暴露的 Prometheus 指标名（供看板提示"这些数字在 Grafana 里叫什么"） */
    private final java.util.List<String> exposedMetrics;

    /** 统计来源说明（前端展示口径提示） */
    @Builder.Default
    private final String source = "进程内滚动窗口 + Micrometer 埋点（kb_rag_*）";
}
