package com.enterprise.kb.vector.service;

import java.util.concurrent.ConcurrentHashMap;

/**
 * 【P6-13 N-04】死信入队幂等守卫。
 *
 * <p><b>要解决什么</b>：冷却态下同一文档的并发删除会同时走到"查无待重试记录 → 插入"
 * 这条路径。原实现的"先 select 再 insert"不是原子操作，两个线程都能查到空，
 * 于是同一文档落下两条 pending 死信，补偿队列出现重复项（数据噪声，
 * 且会让同一次删除被补偿两遍）。</p>
 *
 * <p><b>怎么解决</b>：删除是文档级操作（Milvus 按 {@code doc_id} 过滤删除，chunkIds 仅排查线索），
 * 因此幂等键取 {@code operationType + kbId + docId}。入队前先按幂等键做<b>分层锁</b>串行化
 * "查重 + 插入"，再用一个短时间窗口（默认 60s）记住最近一次入队：窗口内重复投递直接丢弃，
 * 既不新增 pending，也不重复写库。窗口外的再次失败仍然正常合并/更新，
 * 避免把"故障持续期间每次重试"都当成重复而丢失最新错误原因。</p>
 *
 * <p><b>边界</b>：锁与窗口都在进程内，单实例 compose 部署下可完全消除该竞态；
 * 多实例部署时数据库仍可能被两个实例同时插入（本轮不引入唯一索引/分布式锁，
 * 历史重复数据也不清理）。</p>
 *
 * @author 企业智能知识库项目组
 */
final class DeadLetterDedup {

    /** 默认去重窗口：60s（覆盖一次删除的短重试 + 冷却快速失败的时间尺度） */
    static final long DEFAULT_WINDOW_MS = 60_000L;

    /** 锁分片数：按幂等键哈希取模，避免为每个文档建锁对象 */
    private static final int LOCK_STRIPES = 64;

    /** 超过该规模才做一次过期清理，避免每次入队都全表扫描 */
    private static final int PURGE_THRESHOLD = 4_096;

    private final long windowMs;

    /** 幂等键 → 最近一次入队时间（epoch ms） */
    private final ConcurrentHashMap<String, Long> recentEnqueues = new ConcurrentHashMap<>();

    private final Object[] locks = new Object[LOCK_STRIPES];

    DeadLetterDedup() {
        this(DEFAULT_WINDOW_MS);
    }

    DeadLetterDedup(long windowMs) {
        this.windowMs = Math.max(1L, windowMs);
        for (int i = 0; i < LOCK_STRIPES; i++) {
            locks[i] = new Object();
        }
    }

    /**
     * 删除操作的幂等键：{@code delete:kbId:docId}。
     *
     * <p>不使用 fileMd5/chunkIds：docId 已唯一标识文档，且删除是文档级操作，
     * 两条投递路径拿到的 chunkIds 可能一条为 null、一条为列表，纳入键会导致漏去重。
     * fileMd5 需要额外查文档表，对"防重复行"没有增量价值。</p>
     *
     * @param kbId       知识库ID，可空
     * @param documentId 文档ID
     * @return 幂等键
     */
    static String deleteKey(Long kbId, long documentId) {
        return "delete:" + (kbId == null ? "-" : kbId) + ":" + documentId;
    }

    /**
     * 取幂等键对应的锁对象（公平性无关，只需要互斥）。
     *
     * @param key 幂等键
     * @return 锁对象
     */
    Object lockFor(String key) {
        return locks[Math.floorMod(key.hashCode(), LOCK_STRIPES)];
    }

    /**
     * 窗口内是否已入队过同一幂等键。
     *
     * @param key 幂等键
     * @return true 表示重复投递，应直接丢弃
     */
    boolean isDuplicate(String key) {
        Long at = recentEnqueues.get(key);
        if (at == null) {
            return false;
        }
        if (System.currentTimeMillis() - at > windowMs) {
            recentEnqueues.remove(key, at);
            return false;
        }
        return true;
    }

    /**
     * 记录一次成功入队（插入新行或合并到既有 pending 行都算）。
     *
     * @param key 幂等键
     */
    void markEnqueued(String key) {
        recentEnqueues.put(key, System.currentTimeMillis());
        if (recentEnqueues.size() > PURGE_THRESHOLD) {
            long now = System.currentTimeMillis();
            recentEnqueues.entrySet().removeIf(e -> now - e.getValue() > windowMs);
        }
    }

    /**
     * 当前窗口内记录的键数量（仅测试/排障使用）。
     *
     * @return 记录数
     */
    int trackedKeys() {
        return recentEnqueues.size();
    }
}
