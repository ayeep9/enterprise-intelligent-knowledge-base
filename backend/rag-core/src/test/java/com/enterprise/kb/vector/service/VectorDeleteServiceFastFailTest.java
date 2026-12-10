package com.enterprise.kb.vector.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.enterprise.kb.vector.config.VectorGcProperties;
import com.enterprise.kb.vector.mapper.VectorDeleteDeadLetterMapper;
import com.enterprise.kb.vector.metrics.VectorMetricsConstant;
import com.enterprise.kb.vector.store.VectorStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * 【P6-02 D5】向量删除的快速失败与重试边界。
 *
 * <p>对应 T-001 台账 D5：Milvus 停机时 SDK 重试嵌套业务重试，
 * 单条删除阻塞约 10 分钟。修复口径是"已知不可用就直接短路、把重试留给业务层与死信补偿"，
 * 本用例锁住三条边界：</p>
 * <ol>
 *     <li>已知不可用 + 开关打开 → 一次删除都不发；</li>
 *     <li>已知不可用 + 开关关闭 → 退回存量行为，仍按配置次数重试；</li>
 *     <li>可用时 → 只发一次，不额外重试。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("P6-02 D5 向量删除快速失败")
class VectorDeleteServiceFastFailTest {

    private SimpleMeterRegistry meterRegistry;

    private VectorStore vectorStore;

    private VectorDeleteDeadLetterMapper deadLetterMapper;

    private VectorGcProperties properties;

    private VectorDeleteService service;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        vectorStore = mock(VectorStore.class);
        deadLetterMapper = mock(VectorDeleteDeadLetterMapper.class);
        properties = new VectorGcProperties();
        properties.setDeleteAttempts(3);
        properties.setDeleteRetryDelayMs(0L);
        properties.setFailFastOnUnavailable(true);
        service = new VectorDeleteService(vectorStore, deadLetterMapper, properties, meterRegistry);
    }

    @Test
    @DisplayName("【D5】已知不可用时快速失败：不发删除请求、不等待重试")
    void fastFailSkipsRetry() {
        when(vectorStore.isAvailable()).thenReturn(false);

        String error = service.deleteWithRetry(9L, 3, 0L);

        assertThat(error).as("必须返回失败原因，调用方据此落死信").contains("快速失败");
        verify(vectorStore, never()).deleteByDocument(anyLong());
        assertThat(counter(VectorMetricsConstant.DELETE_RESULT_FAST_FAIL)).isEqualTo(1.0D);
    }

    @Test
    @DisplayName("【D5】快速失败开关关闭时保留存量重试行为")
    void fastFailDisabledKeepsRetry() {
        properties.setFailFastOnUnavailable(false);
        when(vectorStore.isAvailable()).thenReturn(false);
        org.mockito.Mockito.doThrow(new IllegalStateException("milvus down"))
                .when(vectorStore).deleteByDocument(anyLong());

        String error = service.deleteWithRetry(9L, 3, 0L);

        assertThat(error).contains("milvus down");
        verify(vectorStore, times(3)).deleteByDocument(9L);
        assertThat(counter(VectorMetricsConstant.DELETE_RESULT_SHORT_RETRY_FAIL)).isEqualTo(1.0D);
        assertThat(counter(VectorMetricsConstant.DELETE_RESULT_FAST_FAIL)).isZero();
    }

    @Test
    @DisplayName("【D5】可用时只删一次，不产生 fast_fail 计数")
    void availableDeletesOnce() {
        when(vectorStore.isAvailable()).thenReturn(true);

        String error = service.deleteWithRetry(9L, 3, 0L);

        assertThat(error).isNull();
        verify(vectorStore, times(1)).deleteByDocument(9L);
        assertThat(counter(VectorMetricsConstant.DELETE_RESULT_SUCCESS)).isEqualTo(1.0D);
        assertThat(counter(VectorMetricsConstant.DELETE_RESULT_FAST_FAIL)).isZero();
    }

    private double counter(String result) {
        io.micrometer.core.instrument.Counter counter = meterRegistry.find(VectorMetricsConstant.VECTOR_DELETE_TOTAL)
                .tag(VectorMetricsConstant.TAG_RESULT, result)
                .counter();
        return counter == null ? 0.0D : counter.count();
    }
}
