package com.enterprise.kb.knowledgebase.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.enterprise.kb.knowledgebase.config.DocCountProperties;
import com.enterprise.kb.knowledgebase.entity.KnowledgeBase;
import com.enterprise.kb.knowledgebase.mapper.KnowledgeBaseMapper;
import com.enterprise.kb.knowledgebase.store.DocCountRedisStore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * 【P2-07】知识库文档计数增量同步（Redis → MySQL）。
 *
 * <p><b>为什么需要它</b>：P2-06 压测定位到热点行——同一知识库并发上传时，
 * 每个请求都会 {@code UPDATE kb_knowledge_base SET doc_count = doc_count + 1}，
 * 对知识库主行持续加排他锁；32 并发下 P95 涨到 4.8s、QPS 下降约 70%。
 * 把计数改为"Redis 累加 + 定时落库"后，上传链路不再触碰知识库主行，热点锁消失。</p>
 *
 * <p><b>同步算法（差值更新，自校正）</b>：对每个知识库取
 * {@code delta = Redis 计数 − 数据库 doc_count}，用一条 SQL 把 delta 加到数据库。
 * 于是：</p>
 * <ul>
 *     <li>同步期间发生的并发上传/删除不会丢失：下一轮差值自然包含它们；</li>
 *     <li>也不会重复累加：落库后数据库与 Redis 一致，下一轮 delta 为 0；</li>
 *     <li>任何一次同步失败都只是"晚一轮收敛"，不影响正确性。</li>
 * </ul>
 *
 * <p><b>多实例</b>：整轮同步由 Redis 分布式锁互斥（{@code SET NX PX} + Lua 释放），
 * 集群内同一时刻只有一台实例落库。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DocCountSyncService {

    private final KnowledgeBaseMapper knowledgeBaseMapper;

    private final DocCountRedisStore redisStore;

    private final DocCountProperties properties;

    /**
     * 定时同步入口（异常绝不外抛：一次失败不影响后续轮次）。
     */
    @Scheduled(fixedDelayString = "${kb.doc-count.sync-interval-ms:60000}",
            initialDelayString = "${kb.doc-count.sync-initial-delay-ms:30000}")
    public void scheduledSync() {
        if (!properties.isSyncEnabled()) {
            return;
        }
        try {
            int synced = syncOnce();
            if (synced > 0) {
                log.info("文档计数增量同步完成 | 本轮落库知识库数={}", synced);
            }
        } catch (Exception ex) {
            log.error("文档计数增量同步异常（本轮跳过） | 原因={}", ex.getMessage(), ex);
        }
    }

    /**
     * 执行一轮同步（带分布式锁，可被单测直接调用）。
     *
     * @return 本轮实际落库的知识库数量；未抢到锁时返回 0
     */
    public int syncOnce() {
        Duration ttl = Duration.ofSeconds(Math.max(5L, properties.getLockTtlSeconds()));
        Optional<String> token = redisStore.tryLock(ttl);
        if (token.isEmpty()) {
            log.debug("未取得文档计数同步锁（其它实例正在同步或 Redis 不可用），本轮跳过");
            return 0;
        }
        try {
            return syncLocked();
        } finally {
            redisStore.releaseLock(token.get());
        }
    }

    /**
     * 持锁后的实际同步逻辑。
     *
     * @return 落库数量
     */
    private int syncLocked() {
        List<KnowledgeBase> bases = knowledgeBaseMapper.selectList(
                Wrappers.<KnowledgeBase>lambdaQuery()
                        .orderByAsc(KnowledgeBase::getId)
                        .last("limit " + Math.max(1, properties.getBatchSize())));

        int synced = 0;
        for (KnowledgeBase base : bases) {
            Optional<Long> redisCount = redisStore.current(base.getId());
            if (redisCount.isEmpty()) {
                // 没有 Redis 计数：未校准或 Redis 不可用，跳过（保持数据库值不动）
                continue;
            }
            long databaseCount = base.getDocCount() == null ? 0L : base.getDocCount();
            long delta = redisCount.get() - databaseCount;
            if (delta == 0L) {
                continue;
            }
            knowledgeBaseMapper.applyDocCountDelta(base.getId(), delta);
            synced++;
            log.info("文档计数增量落库 | kbId={} | 数据库={} | Redis={} | 增量={}",
                    base.getId(), databaseCount, redisCount.get(), delta);
        }
        return synced;
    }
}
