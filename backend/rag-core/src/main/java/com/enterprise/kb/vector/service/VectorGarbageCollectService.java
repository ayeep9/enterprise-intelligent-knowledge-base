package com.enterprise.kb.vector.service;

import com.enterprise.kb.document.entity.KbChunk;
import com.enterprise.kb.document.mapper.KbChunkMapper;
import com.enterprise.kb.vector.config.VectorGcProperties;
import com.enterprise.kb.vector.metrics.VectorMetricsConstant;
import com.enterprise.kb.vector.store.VectorGcLockStore;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 向量垃圾回收（孤儿分片清扫）。
 *
 * <p><b>孤儿分片是怎么来的</b>：解析任务先写向量、后回写文档状态。
 * 若进程在该窗口被 OOM/强杀，切片已经进了向量库，而文档状态没有推进；
 * 之后无论用户删除文档、还是重新解析，那批以旧切片ID为键的向量都不会再有人访问，
 * 却会一直占着检索的 topK 名额（表现为"搜索结果变少"）。</p>
 *
 * <p><b>判定口径</b>：{@code kb_chunk} 中存在、而对应 {@code kb_document} 已不存在或已逻辑删除
 * （{@code deleted = 1}）的切片，即为孤儿分片。这是"以 MySQL 为唯一事实来源"的判定：
 * 向量库不自证清白，只看关系库当前是否还在引用它。</p>
 *
 * <p><b>为什么失败要落死信而不是丢弃</b>：向量库不可用时不能删掉 chunk 行
 * （chunk 行是"这里还有待清理向量"的唯一依据，删掉就再也发现不了），
 * 因此记录死信交给 {@link VectorDeleteRetryService} 退避重试；成功后才物理删除 chunk 行。</p>
 *
 * <p><b>多实例防护</b>：整轮扫描由 Redis 分布式锁互斥，集群内同一时刻只有一台实例真正清扫，
 * 其余实例本轮直接跳过（不重复删除、不重复计日志）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VectorGarbageCollectService {

    private final KbChunkMapper chunkMapper;

    private final VectorDeleteService vectorDeleteService;

    private final VectorGcLockStore lockStore;

    private final VectorGcProperties properties;

    /** [P2-02 埋点] 指标注册表：仅用于观测，不参与任何业务判断 */
    private final MeterRegistry meterRegistry;

    /**
     * 定时清扫入口（异常绝不外抛：一次失败不能影响后续轮次）。
     */
    @Scheduled(fixedDelayString = "${kb.vector.gc.scan-interval-ms:300000}",
            initialDelayString = "${kb.vector.gc.scan-initial-delay-ms:90000}")
    public void scheduledGc() {
        if (!properties.isEnabled()) {
            return;
        }
        try {
            GcResult result = gcOrphans();
            if (result.lockAcquired() && result.cleanedChunks() > 0) {
                log.warn("向量垃圾回收完成 | 清理文档={} | 清理切片={} | 失败文档={}",
                        result.cleanedDocuments(), result.cleanedChunks(), result.failedDocuments());
            }
        } catch (Exception ex) {
            log.error("向量垃圾回收执行异常（本轮跳过） | 原因={}", ex.getMessage(), ex);
        }
    }

    /**
     * 清扫一批孤儿分片（带分布式锁，可被单测直接调用）。
     *
     * @return 本轮结果
     */
    public GcResult gcOrphans() {
        // [P2-02 埋点] 单次执行耗时 Timer（含取锁、扫描、删除向量与切片）
        Timer.Sample sample = Timer.start(meterRegistry);
        try {
            Duration ttl = Duration.ofSeconds(Math.max(5L, properties.getLockTtlSeconds()));
            Optional<String> token = lockStore.tryLock(properties.getLockKey(), ttl);
            if (token.isEmpty()) {
                // [P2-02 埋点] 未取到锁：本轮跳过（多实例互斥或 Redis 不可用）
                runCounter(VectorMetricsConstant.LOCK_FAILED).increment();
                log.debug("未取得向量垃圾回收锁（其它实例正在清扫或 Redis 不可用），本轮跳过");
                return new GcResult(false, 0, 0, 0);
            }
            // [P2-02 埋点] 取到锁：本轮真正执行清扫
            runCounter(VectorMetricsConstant.LOCK_ACQUIRED).increment();
            try {
                return gcOrphansLocked();
            } finally {
                lockStore.release(properties.getLockKey(), token.get());
            }
        } catch (Exception ex) {
            // [P2-02 埋点] 异常打点后按原样抛出：埋点只做观测，绝不吞掉原有异常
            Counter.builder(VectorMetricsConstant.VECTOR_GC_EXCEPTION_TOTAL)
                    .description("向量垃圾回收执行异常计数")
                    .register(meterRegistry)
                    .increment();
            throw ex;
        } finally {
            sample.stop(Timer.builder(VectorMetricsConstant.VECTOR_GC_DURATION)
                    .description("向量垃圾回收单次执行耗时")
                    .register(meterRegistry));
        }
    }

    /**
     * [P2-02 埋点] GC 触发结果计数器。
     *
     * @param lockResult 锁标签值（acquired / failed）
     * @return 计数器
     */
    private Counter runCounter(String lockResult) {
        return Counter.builder(VectorMetricsConstant.VECTOR_GC_RUN_TOTAL)
                .description("向量垃圾回收触发计数（是否取得分布式锁）")
                .tag(VectorMetricsConstant.TAG_LOCK, lockResult)
                .register(meterRegistry);
    }

    /**
     * 持锁后的实际清扫逻辑。
     *
     * @return 清扫结果
     */
    private GcResult gcOrphansLocked() {
        List<KbChunk> orphans = chunkMapper.selectOrphanChunks(Math.max(1, properties.getScanBatchSize()));
        if (orphans.isEmpty()) {
            return new GcResult(true, 0, 0, 0);
        }

        // 按文档聚合：向量删除以文档为单位（Milvus 侧按 doc_id 过滤）
        Map<Long, List<KbChunk>> byDocument = orphans.stream()
                .collect(Collectors.groupingBy(KbChunk::getDocId, LinkedHashMap::new, Collectors.toList()));

        int cleanedDocuments = 0;
        int cleanedChunks = 0;
        int failedDocuments = 0;
        for (Map.Entry<Long, List<KbChunk>> entry : byDocument.entrySet()) {
            Long documentId = entry.getKey();
            List<KbChunk> chunks = entry.getValue();
            List<Long> chunkIds = chunks.stream().map(KbChunk::getId).toList();
            Long kbId = chunks.get(0).getKbId();

            // 失败时保留 chunk 行并落死信：chunk 行是后续继续发现的依据，绝不能先删
            boolean deleted = vectorDeleteService.vectorBatchDelete(documentId, kbId, chunkIds);
            if (!deleted) {
                failedDocuments++;
                continue;
            }
            chunkMapper.deleteBatchIds(chunkIds);
            // [P2-02 埋点] 本轮清理成功的切片数（按切片累加，便于与"孤儿增量"对照）
            Counter.builder(VectorMetricsConstant.VECTOR_GC_CLEAN_CHUNK_TOTAL)
                    .description("向量垃圾回收清理成功的切片数量")
                    .register(meterRegistry)
                    .increment(chunkIds.size());
            cleanedDocuments++;
            cleanedChunks += chunkIds.size();
            log.info("清理孤儿分片 | documentId={} | kbId={} | 切片数={}", documentId, kbId, chunkIds.size());
        }
        return new GcResult(true, cleanedDocuments, cleanedChunks, failedDocuments);
    }

    /**
     * 垃圾回收结果。
     *
     * @param lockAcquired     本轮是否真正取得锁并执行了扫描（false=被其它实例占锁或 Redis 不可用）
     * @param cleanedDocuments 清理成功的文档数
     * @param cleanedChunks    清理成功的切片数
     * @param failedDocuments  向量删除失败（已落死信待补偿）的文档数
     */
    public record GcResult(boolean lockAcquired, int cleanedDocuments, int cleanedChunks, int failedDocuments) {
    }
}
