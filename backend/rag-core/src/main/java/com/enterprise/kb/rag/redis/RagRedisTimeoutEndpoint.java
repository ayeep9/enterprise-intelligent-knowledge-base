package com.enterprise.kb.rag.redis;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.boot.actuate.endpoint.annotation.Selector;
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 【P3-23】Redis 全局超时运维端点。
 *
 * <p>对外路径：</p>
 * <ul>
 *   <li>{@code GET  /actuator/redis/global-timeout}：当前配置 + 线程池状态 + 超时统计；</li>
 *   <li>{@code POST /actuator/redis/global-timeout/reset}：重置统计计数（不动配置、不断线程池）。</li>
 * </ul>
 *
 * <p>鉴权沿用项目既有 Actuator 体系（JWT），与 {@code /actuator/cache/*} 同规则；
 * 返回结构与 P3-21 / P3-22 端点保持一致（{@code status} + 数据字段）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@Endpoint(id = "redis")
@RequiredArgsConstructor
public class RagRedisTimeoutEndpoint {

    /** 只读子路径 */
    private static final String GLOBAL_TIMEOUT = "global-timeout";

    /** 重置子路径 */
    private static final String GLOBAL_TIMEOUT_RESET = "global-timeout/reset";

    /** 【P3-24】批量 pipeline 只读子路径 */
    private static final String BATCH_PIPELINE = "batch-pipeline";

    /** 【P3-24】批量 pipeline 重置子路径 */
    private static final String BATCH_PIPELINE_RESET = "batch-pipeline/reset";

    /** 【P3-25】写 pipeline 只读子路径 */
    private static final String WRITE_PIPELINE = "write-pipeline";

    /** 【P3-25】写 pipeline 重置子路径 */
    private static final String WRITE_PIPELINE_RESET = "write-pipeline/reset";

    /** 【P3-26】批量熔断只读子路径 */
    private static final String BATCH_CIRCUIT = "batch-circuit";

    /** 【P3-26】批量熔断重置子路径 */
    private static final String BATCH_CIRCUIT_RESET = "batch-circuit/reset";

    /** 【P3-27】并发兜底只读子路径 */
    private static final String BATCH_FALLBACK_PARALLEL = "batch-fallback-parallel";

    /** 【P3-27】并发兜底重置子路径 */
    private static final String BATCH_FALLBACK_PARALLEL_RESET = "batch-fallback-parallel/reset";

    /** 【P3-28】L2 写批量只读子路径 */
    private static final String L2_WRITE_BATCH = "l2-write-batch";

    /** 【P3-28】L2 写批量重置子路径 */
    private static final String L2_WRITE_BATCH_RESET = "l2-write-batch/reset";
    /** 【P3-29】读时被动修复只读子路径 */
    private static final String CACHE_READ_REPAIR = "cache-read-repair";

    /** 【P3-29】读时被动修复重置子路径 */
    private static final String CACHE_READ_REPAIR_RESET = "cache-read-repair/reset";

    /** 默认原因 */
    private static final String MANUAL = "manual";

    /** 配置快照服务 */
    private final RagRedisGlobalTimeoutService configService;

    /** 超时包装器 */
    private final RagRedisTimeoutWrapper wrapper;

    /** 【P3-24】批量 pipeline 配置服务 */
    private final RagRedisBatchService batchService;

    /** 【P3-24】批量 pipeline 编排（上下文快照） */
    private final RagRedisBatchPipelineService batchPipelineService;

    /** 【P3-25】写 pipeline 配置服务 */
    private final RagRedisWriteService writeService;

    /** 【P3-25】写 pipeline 编排（运行期快照） */
    private final RagRedisWritePipelineService writePipelineService;

    /** 【P3-26】批量熔断配置服务 */
    private final RagRedisBatchCircuitService batchCircuitService;

    /** 【P3-26】批量熔断状态机 */
    private final RagRedisBatchCircuitBreaker batchCircuitBreaker;

    /** 【P3-27】并发兜底配置快照服务 */
    private final RagBatchFallbackParallelService fallbackParallelService;

    /** 【P3-27】并发兜底执行器（线程池运行时状态） */
    private final RagBatchFallbackParallelExecutorService fallbackParallelExecutor;

    /** 【P3-28】L2 写批量配置快照服务 */
    private final RagL2WriteBatchService l2WriteBatchService;

    /** 【P3-28】L2 写批量编排服务 */
    private final RagL2WriteBatchPipelineService l2WriteBatchPipelineService;
    /** 【P3-29】读修复配置快照服务 */
    private final com.enterprise.kb.rag.caching.layer.RagCacheReadRepairService cacheReadRepairService;

    /** 【P3-29】读修复编排服务 */
    private final com.enterprise.kb.rag.caching.layer.RagCacheReadRepairPipelineService cacheReadRepairPipelineService;

    /**
     * 只读：配置 + 线程池 + 统计。
     *
     * @param name 子路径（{@code global-timeout}）
     * @return 视图
     */
    @ReadOperation
    public Map<String, Object> read(@Selector(match = Selector.Match.ALL_REMAINING) String name) {
        String path = normalize(name);
        if (BATCH_PIPELINE.equals(path)) {
            Map<String, Object> batchView = new LinkedHashMap<>(batchService.view());
            batchView.put("runtime", batchPipelineService.stats());
            batchView.put("status", "success");
            return batchView;
        }
        if (WRITE_PIPELINE.equals(path)) {
            Map<String, Object> writeView = new LinkedHashMap<>(writeService.view());
            writeView.put("runtime", writePipelineService.stats());
            writeView.put("status", "success");
            return writeView;
        }
        if (BATCH_CIRCUIT.equals(path)) {
            Map<String, Object> circuitView = new LinkedHashMap<>(batchCircuitService.view());
            circuitView.put("runtime", batchCircuitBreaker.snapshot());
            circuitView.put("status", "success");
            return circuitView;
        }
        if (BATCH_FALLBACK_PARALLEL.equals(path)) {
            Map<String, Object> fallbackView = new LinkedHashMap<>(fallbackParallelService.view());
            fallbackView.put("runtime", fallbackParallelExecutor.snapshot());
            fallbackView.put("status", "success");
            return fallbackView;
        }
        if (L2_WRITE_BATCH.equals(path)) {
            Map<String, Object> l2View = new LinkedHashMap<>(l2WriteBatchService.view());
            l2View.put("runtime", l2WriteBatchPipelineService.stats());
            l2View.put("status", "success");
            return l2View;
        }
        if (CACHE_READ_REPAIR.equals(path)) {
            Map<String, Object> repairView = new LinkedHashMap<>(cacheReadRepairService.view());
            repairView.put("runtime", cacheReadRepairPipelineService.stats());
            repairView.put("status", "success");
            return repairView;
        }        if (!GLOBAL_TIMEOUT.equals(path)) {
            return Map.of("status", "fail",
                    "message", "未知的只读子路径，仅支持 global-timeout、batch-pipeline、write-pipeline、batch-circuit、batch-fallback-parallel、l2-write-batch 与 cache-read-repair，实际=" + path);
        }
        Map<String, Object> view = new LinkedHashMap<>(configService.view());
        view.put("wrapper", wrapper.stats());
        view.put("status", "success");
        return view;
    }

    /**
     * 写：重置统计计数。
     *
     * @param name   子路径（{@code global-timeout/reset}）
     * @param reason 原因（可空）
     * @return 结果
     */
    @WriteOperation
    public Map<String, Object> write(@Selector(match = Selector.Match.ALL_REMAINING) String name,
                                     @Nullable String reason) {
        String path = normalize(name);
        if (BATCH_PIPELINE_RESET.equals(path)) {
            return resetBatch(reason);
        }
        if (WRITE_PIPELINE_RESET.equals(path)) {
            return resetWrite(reason);
        }
        if (BATCH_CIRCUIT_RESET.equals(path)) {
            return resetBatchCircuit(reason);
        }
        if (L2_WRITE_BATCH_RESET.equals(path)) {
            return resetL2WriteBatch(reason);
        }
        if (BATCH_FALLBACK_PARALLEL_RESET.equals(path)) {
            return resetFallbackParallel(reason);
        }
        if (CACHE_READ_REPAIR_RESET.equals(path)) {
            return resetCacheReadRepair(reason);
        }        if (!GLOBAL_TIMEOUT_RESET.equals(path)) {
            return Map.of("status", "fail",
                    "message", "未知的写操作，仅支持 global-timeout/reset、batch-pipeline/reset、write-pipeline/reset、batch-circuit/reset、batch-fallback-parallel/reset l2-write-batch/reset 与 cache-read-repair/reset，实际=" + path);
        }
        String actualReason = reason == null || reason.isBlank() ? MANUAL : reason;
        long resetTimeouts = wrapper.resetStatistics();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "success");
        result.put("reason", actualReason);
        result.put("resetTimeoutCount", resetTimeouts);
        result.put("wrapper", wrapper.stats());
        log.info("【P3-23】Redis 全局超时统计已重置 | 原因={} | 重置前超时累计={}", actualReason, resetTimeouts);
        return result;
    }

    /**
     * 【P3-24】重置批量 pipeline 统计。
     *
     * @param reason 原因（可空）
     * @return 结果
     */
    private Map<String, Object> resetBatch(String reason) {
        String actualReason = reason == null || reason.isBlank() ? MANUAL : reason;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "success");
        result.put("reason", actualReason);
        result.put("config", batchService.view());
        result.put("runtime", batchPipelineService.stats());
        log.info("【P3-24】批量 pipeline 统计已重置 | 原因={}", actualReason);
        return result;
    }

    /**
     * 【P3-26】重置批量熔断状态与统计。
     *
     * <p>只动批量熔断器：不清 P3-22 单命令熔断器、不碰读写批量队列，避免一次运维动作
     * 把两套熔断窗口一起抹掉，导致排障时看不到真实状态。</p>
     *
     * @param reason 原因（可空）
     * @return 结果
     */
    private Map<String, Object> resetBatchCircuit(String reason) {
        String actualReason = reason == null || reason.isBlank() ? MANUAL : reason;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "success");
        result.put("reason", actualReason);
        result.put("config", batchCircuitService.view());
        result.put("runtime", batchCircuitBreaker.snapshot());
        log.info("【P3-26】批量熔断器已人工复位 | 原因={} | 状态={}", actualReason, batchCircuitBreaker.state());
        return result;
    }
    /**
     * 【P3-27】重置并发兜底统计并重建线程池。
     *
     * <p>运维语义：统计清零 + 线程池换新（旧池 shutdown 后由在跑任务自然结束），
     * 用于故障恢复后把"残留的拒绝计数/旧池参数"清干净；不动 P3-22/P3-26 两套熔断器，
     * 也不动读写批量配置。</p>
     *
     * @param reason 原因（可空）
     * @return 结果
     */
    /**
     * 【P3-28】重置 L2 写批量统计。
     *
     * @param reason 原因（可空）
     * @return 结果
     */
    private Map<String, Object> resetL2WriteBatch(String reason) {
        String actualReason = reason == null || reason.isBlank() ? MANUAL : reason;
        long before = l2WriteBatchPipelineService.resetStatistics();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "success");
        result.put("reason", actualReason);
        result.put("resetFlushCount", before);
        result.put("config", l2WriteBatchService.view());
        result.put("runtime", l2WriteBatchPipelineService.stats());
        log.info("【P3-28】L2 写批量统计已重置 | 原因={} | 重置前累计批次={}", actualReason, before);
        return result;
    }

    /**
     * 【P3-29】重置读修复统计计数（不动配置、不清当前请求队列）。
     *
     * @param reason 原因（可空）
     * @return 结果
     */
    private Map<String, Object> resetCacheReadRepair(String reason) {
        String actualReason = reason == null || reason.isBlank() ? MANUAL : reason;
        long before = cacheReadRepairPipelineService.resetStatistics();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "success");
        result.put("reason", actualReason);
        result.put("resetTriggeredCount", before);
        result.put("config", cacheReadRepairService.view());
        result.put("runtime", cacheReadRepairPipelineService.stats());
        log.info("【P3-29】读修复统计已重置 | 原因={} | 重置前触发累计={}", actualReason, before);
        return result;
    }
    private Map<String, Object> resetFallbackParallel(String reason) {
        String actualReason = reason == null || reason.isBlank() ? MANUAL : reason;
        long resetBefore = fallbackParallelExecutor.resetStatistics();
        fallbackParallelExecutor.resetPool(actualReason);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "success");
        result.put("reason", actualReason);
        result.put("resetRequestCount", resetBefore);
        result.put("config", fallbackParallelService.view());
        result.put("runtime", fallbackParallelExecutor.snapshot());
        log.info("【P3-27】并发兜底统计已重置、线程池已重建 | 原因={} | 重置前累计={}", actualReason, resetBefore);
        return result;
    }

    /**
     * 【P3-25】重置写 pipeline 统计。
     *
     * <p>只清计数，不动配置、不动当前请求的待提交队列（队列属于请求生命周期，
     * 被运维动作清空会导致本请求的留痕静默丢失）。</p>
     *
     * @param reason 原因（可空）
     * @return 结果
     */
    private Map<String, Object> resetWrite(String reason) {
        String actualReason = reason == null || reason.isBlank() ? MANUAL : reason;
        Map<String, Object> reset = writePipelineService.resetStatistics();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "success");
        result.put("reason", actualReason);
        result.putAll(reset);
        result.put("config", writeService.view());
        result.put("runtime", writePipelineService.stats());
        log.info("【P3-25】写 pipeline 统计已重置 | 原因={} | 重置批数={} | 重置命令数={}",
                actualReason, reset.get("resetBatchCount"), reset.get("resetCommandCount"));
        return result;
    }

    /**
     * 逗号串还原成斜杠路径。     *
     * @param name selector 原值
     * @return 规整路径
     */
    private String normalize(String name) {
        if (name == null) {
            return "";
        }
        String path = name.replace(',', '/');
        while (path.startsWith("/")) {
            path = path.substring(1);
        }
        while (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        return path;
    }
}
