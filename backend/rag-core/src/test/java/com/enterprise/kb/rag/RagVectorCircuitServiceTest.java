package com.enterprise.kb.rag;

import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.rag.circuit.RagCircuitConfig;
import com.enterprise.kb.rag.circuit.RagCircuitConfigStore;
import com.enterprise.kb.rag.circuit.RagCircuitProperties;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.service.RagVectorCircuitService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.SocketTimeoutException;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 【P3-06】向量熔断与自适应重试单元测试。
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-06：向量熔断与自适应重试")
@org.junit.jupiter.api.Tag("unit")
class RagVectorCircuitServiceTest {

    private static final long KB_ID = 9951L;

    private RagCircuitProperties properties;
    private RagCircuitConfigStore store;
    private RagVectorCircuitService service;

    @BeforeEach
    void setUp() {
        properties = new RagCircuitProperties();
        properties.setEnabled(true);
        properties.setMaxRetries(2);
        properties.setBackoffBaseMs(50L);
        properties.setWindowSize(4);
        properties.setFailureRateThreshold(0.5D);
        properties.setCooldownMs(200L);
        store = mock(RagCircuitConfigStore.class);
        when(store.get(any())).thenReturn(Optional.empty());
        service = new RagVectorCircuitService(properties, store, new RagRetrievalMetrics(new SimpleMeterRegistry()));
    }

    @Test
    @DisplayName("TC-C1：全局开关关闭 → 完全旁路（不重试、不计窗口，异常直接抛出）")
    void globalSwitchOffShouldBypass() {
        properties.setEnabled(false);
        AtomicInteger calls = new AtomicInteger();
        assertThat(service.call(KB_ID, () -> {
            calls.incrementAndGet();
            return "ok";
        })).isEqualTo("ok");
        assertThat(calls.get()).isEqualTo(1);
        assertThat(service.state(KB_ID)).isEqualTo(RagVectorCircuitService.STATE_CLOSED);
    }

    @Test
    @DisplayName("TC-C2：知识库单独关闭 → 该库不重试不熔断")
    void kbSwitchOffShouldBypass() {
        when(store.get(KB_ID)).thenReturn(Optional.of(RagCircuitConfig.builder()
                .enabled(false).maxRetries(-1).windowSize(0).failureRateThreshold(0).cooldownMs(0).build()));
        AtomicInteger calls = new AtomicInteger();
        // 关闭即完全旁路：不重试、不熔断，异常按基线语义原样抛出
        try {
            service.call(KB_ID, () -> {
                calls.incrementAndGet();
                throw new IllegalStateException("read timed out");
            });
            throw new AssertionError("关闭熔断时异常应原样抛出");
        } catch (IllegalStateException expected) {
            assertThat(expected.getMessage()).isEqualTo("read timed out");
        }
        assertThat(calls.get()).as("关闭时不重试，只调用一次").isEqualTo(1);
    }

    @Test
    @DisplayName("TC-C3：可重试异常 → 按指数退避重试直到成功")
    void retryableExceptionShouldRetry() {
        AtomicInteger calls = new AtomicInteger();
        String result = service.call(KB_ID, () -> {
            if (calls.incrementAndGet() < 3) {
                throw new IllegalStateException("connect timed out");
            }
            return "recovered";
        });
        assertThat(result).isEqualTo("recovered");
        assertThat(calls.get()).isEqualTo(3);
        assertThat(service.state(KB_ID)).isEqualTo(RagVectorCircuitService.STATE_CLOSED);
    }

    @Test
    @DisplayName("TC-C4：可重试异常重试耗尽 → 返回 null（降级）")
    void retryExhaustedShouldDegrade() {
        AtomicInteger calls = new AtomicInteger();
        String result = service.call(KB_ID, () -> {
            calls.incrementAndGet();
            throw new IllegalStateException("read timed out");
        });
        assertThat(result).isNull();
        assertThat(calls.get()).as("1 次原始 + maxRetries 次重试").isEqualTo(3);
    }

    @Test
    @DisplayName("TC-C5：不可重试异常（业务异常）→ 不重试直接失败")
    void nonRetryableExceptionShouldFailFast() {
        AtomicInteger calls = new AtomicInteger();
        String result = service.call(KB_ID, () -> {
            calls.incrementAndGet();
            throw new BusinessException(ResultCode.KB_ACCESS_DENIED);
        });
        assertThat(result).isNull();
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("TC-C6：失败率达到阈值 → 熔断打开并快速失败；冷却后半开探测成功闭合")
    void circuitShouldOpenThenHalfOpenRecover() throws Exception {
        // 连续失败打满窗口（阈值 0.5、窗口 4）→ 打开
        for (int i = 0; i < 4; i++) {
            service.call(KB_ID, () -> {
                throw new IllegalStateException("query timed out");
            });
        }
        assertThat(service.state(KB_ID)).isEqualTo(RagVectorCircuitService.STATE_OPEN);

        AtomicInteger calls = new AtomicInteger();
        assertThat(service.call(KB_ID, () -> {
            calls.incrementAndGet();
            return "should-not-run";
        })).as("熔断打开期快速失败").isNull();
        assertThat(calls.get()).as("熔断期不发起真实调用").isZero();

        // 冷却结束后半开探测（成功 → 闭合）
        Thread.sleep(properties.getCooldownMs() + 50);
        assertThat(service.call(KB_ID, () -> "recovered")).isEqualTo("recovered");
        assertThat(service.state(KB_ID)).isEqualTo(RagVectorCircuitService.STATE_CLOSED);
    }

    @Test
    @DisplayName("TC-C7：熔断重试配置指纹随知识库配置变化（缓存联动）")
    void fingerprintShouldChangeWithConfig() {
        String before = service.configFingerprint(List.of(KB_ID));
        when(store.get(KB_ID)).thenReturn(Optional.of(RagCircuitConfig.builder()
                .enabled(true).maxRetries(5).windowSize(10).failureRateThreshold(0.3D).cooldownMs(1000L).build()));
        assertThat(service.configFingerprint(List.of(KB_ID))).isNotEqualTo(before).hasSize(16);
    }
}
