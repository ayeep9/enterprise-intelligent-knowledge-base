package com.enterprise.kb.vector.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.enterprise.kb.vector.config.VectorGcProperties;
import com.enterprise.kb.vector.entity.VectorDeleteDeadLetter;
import com.enterprise.kb.vector.mapper.VectorDeleteDeadLetterMapper;
import com.enterprise.kb.vector.metrics.VectorMetricsConstant;
import com.enterprise.kb.vector.store.VectorStore;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 【P6-13 N-04】冷却态并发删除同一文档：死信入队幂等。
 *
 * <p>T-008 复现的现象是"一篇文档两条 pending 死信"：两个删除请求同时走到
 * "查无 pending → 插入"，原实现没有原子性。本用例锁住：</p>
 * <ol>
 *     <li>同一文档短窗口内重复投递只落一条死信，第二次直接丢弃；</li>
 *     <li>重复拦截有独立指标 {@code dl_dup_skip_total{op=delete}}；</li>
 *     <li>不同文档之间互不影响，不会被误去重。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("P6-13 N-04 死信删除幂等")
class VectorDeleteServiceDeadLetterDedupTest {

    private SimpleMeterRegistry meterRegistry;

    private VectorStore vectorStore;

    private VectorDeleteDeadLetterMapper deadLetterMapper;

    private VectorDeleteService service;

    @BeforeEach
    void setUp() {
        // lambdaUpdate 需要 MyBatis-Plus 的实体元数据缓存；纯单测没有 Spring 容器，手动初始化一次
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""),
                VectorDeleteDeadLetter.class);
        meterRegistry = new SimpleMeterRegistry();
        vectorStore = mock(VectorStore.class);
        deadLetterMapper = mock(VectorDeleteDeadLetterMapper.class);
        VectorGcProperties properties = new VectorGcProperties();
        properties.setDeleteAttempts(1);
        properties.setDeleteRetryDelayMs(0L);
        properties.setFailFastOnUnavailable(true);
        properties.setMaxRetry(5);
        service = new VectorDeleteService(vectorStore, deadLetterMapper, properties, meterRegistry);
        // 冷却态：删除直接快速失败 → 必然进入死信入队路径
        when(vectorStore.isAvailable()).thenReturn(false);
        when(deadLetterMapper.selectOne(any())).thenReturn(null);
    }

    @Test
    @DisplayName("【N-04】同一文档窗口内重复删除：只插入一条 pending，重复投递被拦截")
    void duplicateDeleteEnqueuesOnce() {
        assertThat(service.vectorBatchDelete(101L, 9L, null)).isFalse();
        assertThat(service.vectorBatchDelete(101L, 9L, null)).isFalse();

        verify(deadLetterMapper, times(1)).insert(any(VectorDeleteDeadLetter.class));
        assertThat(dupSkipCount()).as("第二次投递命中幂等窗口，必须计数").isEqualTo(1.0D);
    }

    @Test
    @DisplayName("【N-04】不同文档不会被误去重：各自落一条 pending")
    void differentDocumentsAreNotDeduped() {
        service.vectorBatchDelete(201L, 9L, null);
        service.vectorBatchDelete(202L, 9L, null);

        verify(deadLetterMapper, times(2)).insert(any(VectorDeleteDeadLetter.class));
        assertThat(dupSkipCount()).isZero();
    }

    @Test
    @DisplayName("【N-04】并发删除同一文档：只落一条 pending，其余全部命中拦截")
    void concurrentDeletesEnqueueOnce() throws Exception {
        int threads = 4;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        List<Throwable> errors = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        service.vectorBatchDelete(301L, 9L, null);
                    } catch (Throwable ex) {
                        synchronized (errors) {
                            errors.add(ex);
                        }
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }

        assertThat(errors).as("并发删除不能因去重把异常抛给调用方").isEmpty();
        verify(deadLetterMapper, times(1)).insert(any(VectorDeleteDeadLetter.class));
        assertThat(dupSkipCount()).as("其余 3 个并发请求都应被拦截").isEqualTo(3.0D);
    }

    @Test
    @DisplayName("【N-04】窗口内已有 pending 行：合并更新而不新增（历史行为保持）")
    void existingPendingIsMerged() {
        VectorDeleteDeadLetter existing = new VectorDeleteDeadLetter();
        existing.setId(77L);
        when(deadLetterMapper.selectOne(any())).thenReturn(existing);

        service.vectorBatchDelete(401L, 9L, null);

        verify(deadLetterMapper, times(1)).update(org.mockito.ArgumentMatchers.isNull(),
                any());
        verify(deadLetterMapper, times(0)).insert(any(VectorDeleteDeadLetter.class));
        assertThat(dupSkipCount()).as("首次合并走既有更新路径，不算窗口拦截").isZero();
    }

    private double dupSkipCount() {
        io.micrometer.core.instrument.Counter counter = meterRegistry
                .find(VectorMetricsConstant.VECTOR_DL_DUP_SKIP_TOTAL)
                .tag(VectorMetricsConstant.TAG_OP, VectorMetricsConstant.OP_DELETE)
                .counter();
        return counter == null ? 0.0D : counter.count();
    }
}
