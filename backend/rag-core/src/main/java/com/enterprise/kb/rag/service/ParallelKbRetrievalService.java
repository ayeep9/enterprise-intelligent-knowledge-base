package com.enterprise.kb.rag.service;

import com.enterprise.kb.rag.caching.RagCacheKey;
import com.enterprise.kb.rag.dto.RagChunk;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.parallel.RagMergeStrategy;
import com.enterprise.kb.rag.parallel.RagParallelConfig;
import com.enterprise.kb.rag.parallel.RagParallelConfigStore;
import com.enterprise.kb.rag.parallel.RagParallelProperties;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.concurrent.DelegatingSecurityContextExecutorService;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * 【P3-07】多知识库并行检索与结果合并（只改造"多库入口"，单库检索逻辑保持原样）。
 *
 * <p><b>隔离</b>：独立自定义线程池（有界队列 + 调用者执行拒绝策略），与主业务线程池隔离。</p>
 *
 * <p><b>降级</b>：单个知识库子任务超时/异常时丢弃该库结果、记录失败库列表，其余正常合并（partial_fail），
 * 绝不阻塞整体查询。</p>
 *
 * <p><b>合并</b>：先按 chunkId 全局去重（保留最高分），再按策略排序：
 * {@code mixed}=全局分数排序；{@code separate}=按库分组、组内分数、组间优先级。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class ParallelKbRetrievalService {

    /** 状态：全部成功 */
    public static final String STATUS_SUCCESS = "success";

    /** 状态：部分知识库失败 */
    public static final String STATUS_PARTIAL_FAIL = "partial_fail";

    /** 状态：全部失败 */
    public static final String STATUS_FAIL = "fail";

    private final RagParallelProperties properties;

    private final RagParallelConfigStore configStore;

    private final RagRetrievalMetrics metrics;

    private final ExecutorService executor;

    public ParallelKbRetrievalService(RagParallelProperties properties, RagParallelConfigStore configStore,
                                      RagRetrievalMetrics metrics) {
        this.properties = properties;
        this.configStore = configStore;
        this.metrics = metrics;
        int core = Math.max(1, properties.getCorePoolSize());
        int max = Math.max(core, properties.getMaxPoolSize());
        ThreadPoolExecutor threadPool = new ThreadPoolExecutor(core, max, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(Math.max(1, properties.getQueueCapacity())),
                runnable -> {
                    Thread thread = new Thread(runnable, "rag-parallel-kb");
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.CallerRunsPolicy());
        // 【P3-07】子任务体沿用既有单库链路，而单库链路内部（RetrievalService.search）会读取
        //   SecurityContextHolder 中的当前登录用户（ThreadLocal，不跨线程传递）。
        //   若不传递，工作线程会因"未登录"直接抛错，导致多库并行检索恒定返回空结果。
        //   这里用 DelegatingSecurityContextExecutorService：在【提交时】捕获请求线程的安全上下文，
        //   在【执行时】设置、执行完恢复/清理，既保证鉴权可用，也不会把上下文泄漏给后续复用线程的任务。
        this.executor = new DelegatingSecurityContextExecutorService(threadPool);
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    /**
     * 是否需要走并行路径（全局开关 + 多库 + 至少一个库允许并行）。
     *
     * @param scopeKbIds 本次检索范围
     * @return true=并行
     */
    public boolean shouldParallel(List<Long> scopeKbIds) {
        if (!properties.isEnabled() || scopeKbIds == null || scopeKbIds.size() <= 1) {
            return false;
        }
        return scopeKbIds.stream().anyMatch(this::enabledFor);
    }

    /**
     * 判断某知识库是否参与并行（未配置的库跟随全局）。
     *
     * @param kbId 知识库ID
     * @return true=参与并行
     */
    public boolean enabledFor(Long kbId) {
        return configStore.get(kbId).map(RagParallelConfig::isEnabled).orElse(true);
    }

    /**
     * 并行执行多知识库检索并按策略合并。
     *
     * @param scopeKbIds 知识库范围
     * @param singleKb   单库检索函数（对该库执行既有完整检索：召回 + 权限兜底 + 重排 + 熔断保护）
     * @return 合并结果
     */
    public ParallelOutcome retrieve(List<Long> scopeKbIds, Function<Long, List<RagChunk>> singleKb) {
        long startAt = System.currentTimeMillis();
        List<Long> parallelKbs = new ArrayList<>();
        List<Long> serialKbs = new ArrayList<>();
        for (Long kbId : scopeKbIds) {
            if (enabledFor(kbId)) {
                parallelKbs.add(kbId);
            } else {
                serialKbs.add(kbId);
            }
        }

        Map<Long, List<RagChunk>> byKb = new LinkedHashMap<>();
        List<Long> failedKbs = new ArrayList<>();
        Map<Long, Long> taskCosts = new LinkedHashMap<>();

        // ① 并行部分：每库一个子任务，带超时；单库失败只丢该库
        Map<Long, CompletableFuture<List<RagChunk>>> futures = new LinkedHashMap<>();
        Map<Long, Long> startTimes = new LinkedHashMap<>();
        for (Long kbId : parallelKbs) {
            startTimes.put(kbId, System.currentTimeMillis());
            futures.put(kbId, CompletableFuture.supplyAsync(() -> singleKb.apply(kbId), executor)
                    .orTimeout(Math.max(100L, properties.getTaskTimeoutMs()), TimeUnit.MILLISECONDS));
        }
        for (Long kbId : parallelKbs) {
            try {
                byKb.put(kbId, futures.get(kbId).join());
                long cost = System.currentTimeMillis() - startTimes.get(kbId);
                taskCosts.put(kbId, cost);
                // 【P3-07】子任务耗时埋点（kbId 维度，供 P95 看板）：纯观测，不参与判定
                metrics.recordParallelTaskDuration(kbId, cost);
            } catch (Exception ex) {
                failedKbs.add(kbId);
                long cost = System.currentTimeMillis() - startTimes.get(kbId);
                taskCosts.put(kbId, cost);
                // 【P3-07】失败/超时子任务同样计入耗时分布，并单独累计超时次数（kbId 维度）
                boolean taskTimeout = isTaskTimeout(ex);
                metrics.recordParallelTaskDuration(kbId, cost);
                if (taskTimeout) {
                    metrics.recordParallelTaskTimeout(kbId);
                }
                log.warn("【P3-07】并行知识库检索失败，丢弃该库结果 | kbId={} | 超时={} | 原因={}",
                        kbId, taskTimeout, ex.getMessage());
            }
        }

        // ② 串行部分：未参与并行的知识库按原逻辑逐个检索（保持基线语义）
        for (Long kbId : serialKbs) {
            long kbStart = System.currentTimeMillis();
            try {
                byKb.put(kbId, singleKb.apply(kbId));
                taskCosts.put(kbId, System.currentTimeMillis() - kbStart);
            } catch (Exception ex) {
                failedKbs.add(kbId);
                taskCosts.put(kbId, System.currentTimeMillis() - kbStart);
                log.warn("【P3-07】串行知识库检索失败，丢弃该库结果 | kbId={} | 原因={}", kbId, ex.getMessage());
            }
        }

        List<RagChunk> merged = merge(byKb, scopeKbIds);
        String status = failedKbs.isEmpty() ? STATUS_SUCCESS
                : (failedKbs.size() >= scopeKbIds.size() ? STATUS_FAIL : STATUS_PARTIAL_FAIL);
        long elapsed = System.currentTimeMillis() - startAt;
        metrics.recordParallelRetrieval(status, parallelKbs.size(), elapsed);
        log.info("【P3-07】多库检索完成 | 库数={} | 并行库={} | 串行库={} | 失败库={} | 去重后分片={} | 策略={} | 耗时={}ms",
                scopeKbIds.size(), parallelKbs.size(), serialKbs.size(), failedKbs,
                merged.size(), resolveStrategy(), elapsed);
        return new ParallelOutcome(merged, status, failedKbs, taskCosts, elapsed);
    }

    /**
     * 【P3-07】判定子任务异常是否由 {@code orTimeout} 触发。
     *
     * <p>{@code join()} 抛出的是包装了 {@link TimeoutException} 的 {@code CompletionException}，
     * 因此沿 cause 链识别。<b>该方法只用于超时指标计数，不改变失败库 / partial_fail 判定</b>。</p>
     *
     * @param ex 子任务异常
     * @return true=超时
     */
    private boolean isTaskTimeout(Throwable ex) {
        Throwable cause = ex;
        int depth = 0;
        while (cause != null && depth++ < 8) {
            if (cause instanceof TimeoutException) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }

    /**
     * 合并去重并排序。
     *
     * @param byKb       各库分片
     * @param scopeKbIds 范围顺序（separate 兜底优先级）
     * @return 合并后的分片
     */
    private List<RagChunk> merge(Map<Long, List<RagChunk>> byKb, List<Long> scopeKbIds) {
        Map<Long, RagChunk> deduped = new LinkedHashMap<>();
        for (List<RagChunk> chunks : byKb.values()) {
            if (chunks == null) {
                continue;
            }
            for (RagChunk chunk : chunks) {
                deduped.merge(chunk.getChunkId(), chunk,
                        (existing, candidate) -> existing.getScore() >= candidate.getScore() ? existing : candidate);
            }
        }
        if (RagMergeStrategy.SEPARATE.equals(resolveStrategy())) {
            return deduped.values().stream()
                    .sorted(Comparator
                            .comparingInt((RagChunk chunk) -> priorityOf(chunk.getKbId(), scopeKbIds))
                            .thenComparing(Comparator.comparingDouble(RagChunk::getScore).reversed()))
                    .toList();
        }
        return deduped.values().stream()
                .sorted(Comparator.comparingDouble(RagChunk::getScore).reversed())
                .toList();
    }

    /**
     * 知识库优先级（未配置时按范围顺序兜底）。
     *
     * @param kbId       知识库ID
     * @param scopeKbIds 范围顺序
     * @return 优先级序号
     */
    private int priorityOf(Long kbId, List<Long> scopeKbIds) {
        Integer configured = configStore.get(kbId).map(RagParallelConfig::getPriority).orElse(null);
        if (configured != null && configured > 0) {
            return configured;
        }
        int index = scopeKbIds.indexOf(kbId);
        return index < 0 ? Integer.MAX_VALUE : index + 1;
    }

    /**
     * 当前合并策略。
     *
     * @return mixed / separate
     */
    public String resolveStrategy() {
        return RagMergeStrategy.normalize(properties.getMergeStrategy());
    }

    /**
     * 并行检索配置指纹（参与 P3-02 缓存 key：配置变更 → 旧缓存自动失效）。
     *
     * @param kbIds 本次检索范围
     * @return 指纹短哈希
     */
    public String configFingerprint(List<Long> kbIds) {
        StringBuilder sb = new StringBuilder(properties.configFingerprint());
        if (kbIds != null) {
            for (Long kbId : kbIds.stream().filter(Objects::nonNull).distinct().sorted().toList()) {
                RagParallelConfig config = configStore.get(kbId).orElse(null);
                sb.append(';').append(kbId).append('=').append(config == null ? "follow"
                        : (config.isEnabled() ? "on" : "off") + ":" + config.getPriority());
            }
        }
        return RagCacheKey.sha256(sb.toString()).substring(0, 16);
    }

    /**
     * 并行检索结果。
     *
     * @param chunks    合并后的分片
     * @param status    状态（success / partial_fail / fail）
     * @param failedKbs 失败的知识库
     * @param taskCosts 各库子任务耗时
     * @param elapsedMs 总耗时
     * @author 企业智能知识库项目组
     */
    public record ParallelOutcome(List<RagChunk> chunks, String status, List<Long> failedKbs,
                                  Map<Long, Long> taskCosts, long elapsedMs) {
    }
}
