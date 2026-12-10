package com.enterprise.kb.rag.redis;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-25】写缓冲队列的单元语义。
 *
 * <p>上下文是请求级 ThreadLocal，写队列与读预取状态**完全独立**：本类只验证写侧，
 * 不触碰 P3-24 的 prefetch 字段，确保两套通路互不干扰。</p>
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class RagRedisWriteBatchContextTest {

    private RagRedisBatchContext context;

    @AfterEach
    void tearDown() {
        RagRedisBatchContext.close();
    }

    private RagRedisBatchContext open(int threshold, int maxBatch, List<String> excludes,
                                      java.util.function.Consumer<String> flusher) {
        context = RagRedisBatchContext.open("trace-w");
        context.configureWrites(true, threshold, maxBatch,
                key -> excludes.stream().anyMatch(key::startsWith), flusher);
        return context;
    }

    @Test
    @DisplayName("TC-WB1 装配后可缓冲，入队计数递增")
    void enqueueIncrementsCounters() {
        open(2, 10, List.of("kb:rag:cache"), reason -> { });
        assertThat(context.writeBuffering()).isTrue();
        assertThat(context.enqueueWrite(new RagRedisWriteOp("kb:rag:trace:1", "v", 0L))).isTrue();
        assertThat(context.writeQueueSize()).isEqualTo(1);
        assertThat(context.writeEnqueuedCount()).isEqualTo(1L);
        assertThat(context.writeFlushedCount()).isZero();
    }

    @Test
    @DisplayName("TC-WB2 排除前缀命中即不缓冲")
    void excludedPrefixIsNotBuffered() {
        open(2, 10, List.of("kb:rag:cache"), reason -> { });
        assertThat(context.isWriteExcluded("kb:rag:cache:q:1")).isTrue();
        assertThat(context.isWriteExcluded("kb:rag:trace:1")).isFalse();
        assertThat(context.enqueueWrite(new RagRedisWriteOp("kb:rag:cache:q:1", "v", 0L))).isFalse();
        assertThat(context.writeQueueSize()).isZero();
    }

    @Test
    @DisplayName("TC-WB3 未达阈值不触发刷写")
    void belowThresholdDoesNotFlush() {
        AtomicInteger calls = new AtomicInteger();
        open(3, 10, List.of(), reason -> calls.incrementAndGet());
        context.enqueueWrite(new RagRedisWriteOp("k1", "v", 0L));
        context.enqueueWrite(new RagRedisWriteOp("k2", "v", 0L));
        assertThat(context.tryFlushWrite("auto_threshold")).isFalse();
        assertThat(calls.get()).isZero();
        assertThat(context.writeQueueSize()).isEqualTo(2);
    }

    @Test
    @DisplayName("TC-WB4 达到阈值触发一次刷写并透传原因")
    void reachingThresholdFlushes() {
        AtomicReference<String> reason = new AtomicReference<>();
        open(2, 10, List.of(), reason::set);
        context.enqueueWrite(new RagRedisWriteOp("k1", "v", 0L));
        context.enqueueWrite(new RagRedisWriteOp("k2", "v", 0L));
        assertThat(context.tryFlushWrite("auto_threshold")).isTrue();
        assertThat(reason.get()).isEqualTo("auto_threshold");
    }

    @Test
    @DisplayName("TC-WB5 drainWrites 取走并清空队列")
    void drainClearsQueue() {
        open(2, 10, List.of(), reason -> { });
        context.enqueueWrite(new RagRedisWriteOp("k1", "v", 0L));
        context.enqueueWrite(new RagRedisWriteOp("k2", "v", 5L));
        List<RagRedisWriteOp> ops = context.drainWrites();
        assertThat(ops).hasSize(2);
        assertThat(ops.get(1).hasTtl()).isTrue();
        assertThat(context.writeQueueSize()).isZero();
        assertThat(context.drainWrites()).isEmpty();
    }

    @Test
    @DisplayName("TC-WB6 刷写期间禁止再入队（防递归提交）")
    void flushingBlocksEnqueue() {
        open(2, 10, List.of(), reason -> { });
        context.writeFlushing(true);
        assertThat(context.enqueueWrite(new RagRedisWriteOp("k1", "v", 0L))).isFalse();
        assertThat(context.writeQueueSize()).isZero();
        context.writeFlushing(false);
        assertThat(context.enqueueWrite(new RagRedisWriteOp("k1", "v", 0L))).isTrue();
    }

    @Test
    @DisplayName("TC-WB7 skip 生效后写缓冲整体关闭")
    void skipDisablesBuffering() {
        open(2, 10, List.of(), reason -> { });
        context.skip(true);
        assertThat(context.writeBuffering()).isFalse();
        assertThat(context.isWriteExcluded("kb:test:1")).isTrue();
        assertThat(context.enqueueWrite(new RagRedisWriteOp("kb:test:1", "v", 0L))).isFalse();
    }

    @Test
    @DisplayName("TC-WB8 刷出计数与关闭清理")
    void recordFlushedAndClose() {
        open(2, 10, List.of(), reason -> { });
        context.recordWriteFlushed(3);
        assertThat(context.writeFlushedCount()).isEqualTo(3L);
        RagRedisBatchContext.close();
        assertThat(RagRedisBatchContext.current()).isNull();
    }
}
