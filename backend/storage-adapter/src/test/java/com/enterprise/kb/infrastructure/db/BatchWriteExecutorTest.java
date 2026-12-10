package com.enterprise.kb.infrastructure.db;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.DeadlockLoserDataAccessException;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 批量写入执行器单元测试。
 *
 * <p>重点验证：分批边界正确、统计准确、失败被归类为带上下文的写入失败，
 * 且<b>包装后的死锁异常仍能被 R-22 的重试器识别</b>（兜底链路不失效）。</p>
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class BatchWriteExecutorTest {

    private BatchWriteProperties properties;

    private BatchWriteExecutor executor;

    @BeforeEach
    void setUp() {
        properties = new BatchWriteProperties();
        properties.setChunkSize(50);
        executor = new BatchWriteExecutor(properties);
    }

    @Test
    @DisplayName("按批次大小切分：105 条 / 50 → 3 批（50、50、5），顺序不丢不错")
    void shouldSplitIntoBatchesPreservingOrder() {
        List<Integer> items = IntStream.rangeClosed(1, 105).boxed().toList();
        List<Integer> batchSizes = new ArrayList<>();
        List<Integer> received = new ArrayList<>();

        BatchWriteResult result = executor.writeInBatches("单测：分批", items, batch -> {
            batchSizes.add(batch.size());
            received.addAll(batch);
            return batch.size();
        });

        assertThat(batchSizes).containsExactly(50, 50, 5);
        assertThat(received).containsExactlyElementsOf(items);
        assertThat(result.batchCount()).isEqualTo(3);
        assertThat(result.itemCount()).isEqualTo(105);
        assertThat(result.affectedRows()).isEqualTo(105);
        assertThat(result.elapsedMs()).isGreaterThanOrEqualTo(0L);
    }

    @Test
    @DisplayName("整除与不足一批的边界：100 条 → 2 批；1 条 → 1 批")
    void shouldHandleBatchBoundaries() {
        List<Integer> twoBatches = new ArrayList<>();
        BatchWriteResult hundred = executor.writeInBatches("单测：整除",
                IntStream.rangeClosed(1, 100).boxed().toList(),
                batch -> {
                    twoBatches.add(batch.size());
                    return batch.size();
                });
        assertThat(twoBatches).containsExactly(50, 50);
        assertThat(hundred.batchCount()).isEqualTo(2);

        AtomicInteger calls = new AtomicInteger();
        BatchWriteResult single = executor.writeInBatches("单测：单条", List.of(1), batch -> {
            calls.incrementAndGet();
            return batch.size();
        });
        assertThat(calls.get()).isEqualTo(1);
        assertThat(single.batchCount()).isEqualTo(1);
        assertThat(single.itemCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("空集合/null：不产生任何 SQL，也不调用写入动作")
    void shouldSkipEmptyInput() {
        AtomicInteger calls = new AtomicInteger();

        BatchWriteResult empty = executor.writeInBatches("单测：空集合", Collections.emptyList(), batch -> {
            calls.incrementAndGet();
            return 0;
        });
        BatchWriteResult nullItems = executor.writeInBatches("单测：null", null, batch -> {
            calls.incrementAndGet();
            return 0;
        });

        assertThat(calls.get()).isZero();
        assertThat(empty.batchCount()).isZero();
        assertThat(empty.itemCount()).isZero();
        assertThat(nullItems.itemCount()).isZero();
    }

    @Test
    @DisplayName("批次大小容错：配置为 0 或负数时按 1 处理（退化为逐条，不产生空批）")
    void shouldClampBatchSizeToOne() {
        properties.setChunkSize(0);
        assertThat(executor.batchSize()).isEqualTo(1);

        properties.setChunkSize(-5);
        assertThat(executor.batchSize()).isEqualTo(1);

        AtomicInteger calls = new AtomicInteger();
        BatchWriteResult result = executor.writeInBatches("单测：逐条",
                List.of("a", "b", "c"), batch -> {
                    calls.incrementAndGet();
                    return batch.size();
                });

        assertThat(calls.get()).isEqualTo(3);
        assertThat(result.batchCount()).isEqualTo(3);
    }

    @Test
    @DisplayName("失败归类：抛出带批次上下文的 BatchWriteException，并保留原始异常为 cause")
    void shouldWrapFailureWithBatchContext() {
        properties.setChunkSize(50);
        SQLException root = new SQLException("Data too long for column 'content'", "22001", 1406);

        assertThatThrownBy(() -> executor.writeInBatches("单测：失败上下文",
                IntStream.rangeClosed(1, 105).boxed().toList(),
                batch -> {
                    // 第二批炸掉：第一批已写入 50 条
                    if (batch.get(0) == 51) {
                        throw new RuntimeException("包装层", root);
                    }
                    return batch.size();
                }))
                .isInstanceOf(BatchWriteException.class)
                .hasMessageContaining("批量写入失败")
                .hasMessageContaining("失败批次=2/3")
                .hasMessageContaining("本批条数=50")
                .hasMessageContaining("已成功写入=50 条")
                .hasMessageContaining("Data too long for column 'content'")
                .hasRootCause(root);
    }

    @Test
    @DisplayName("★兜底不失效：被包装的死锁异常仍能被 R-22 的重试器识别")
    void shouldKeepDeadlockDetectableThroughWrapper() {
        DeadlockLoserDataAccessException deadlock = new DeadlockLoserDataAccessException(
                "Deadlock found when trying to get lock; try restarting transaction",
                new SQLException("Deadlock found when trying to get lock; try restarting transaction", "40001", 1213));
        AtomicReference<RuntimeException> thrown = new AtomicReference<>();

        try {
            executor.writeInBatches("单测：死锁包装", List.of(1, 2, 3), batch -> {
                throw deadlock;
            });
        } catch (RuntimeException ex) {
            thrown.set(ex);
        }

        assertThat(thrown.get()).isInstanceOf(BatchWriteException.class);
        assertThat(DeadlockRetryExecutor.isDeadlock(thrown.get()))
                .as("批量写入包装层不能拍平死锁异常，否则 R-22 兜底重试会失效")
                .isTrue();
    }

    @Test
    @DisplayName("非死锁失败不会被误判为死锁（不会触发无意义重试）")
    void shouldNotMistakeOtherFailureForDeadlock() {
        AtomicReference<RuntimeException> thrown = new AtomicReference<>();

        try {
            executor.writeInBatches("单测：唯一键冲突", List.of(1), batch -> {
                throw new RuntimeException("Duplicate entry '1-0' for key 'uk_chunk_doc_index'");
            });
        } catch (RuntimeException ex) {
            thrown.set(ex);
        }

        assertThat(DeadlockRetryExecutor.isDeadlock(thrown.get())).isFalse();
    }

    @Test
    @DisplayName("默认配置为 50，且 kb.db.batch.chunk-size 能真正绑定到配置类")
    void shouldBindBatchSizeConfiguration() {
        assertThat(new BatchWriteProperties().getChunkSize()).as("需求约定的默认值").isEqualTo(50);

        // 键名写错时 Spring 会静默忽略，调参会"看起来配了但没生效"，所以显式验证绑定
        new ApplicationContextRunner()
                .withUserConfiguration(BatchPropertiesBindingConfig.class)
                .withPropertyValues("kb.db.batch.chunk-size=7")
                .run(context -> assertThat(context.getBean(BatchWriteProperties.class).getChunkSize()).isEqualTo(7));
    }

    /** 仅用于配置绑定验证的极简上下文 */
    @org.springframework.context.annotation.Configuration
    @org.springframework.boot.context.properties.EnableConfigurationProperties(BatchWriteProperties.class)
    static class BatchPropertiesBindingConfig {
    }
}
