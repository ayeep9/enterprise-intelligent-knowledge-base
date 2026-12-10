package com.enterprise.kb.rag.redis;

import com.enterprise.kb.rag.caching.layer.RagCacheCircuitBreakerService;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-26】批量熔断状态机。
 *
 * <p>只测状态流转与窗口语义：CLOSED → OPEN → HALF_OPEN → CLOSED / OPEN，
 * 以及"总开关关闭时只计数不熔断"。</p>
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class RagRedisBatchCircuitStateTest {

    private static ValidatorFactory factory;

    @BeforeAll
    static void setUpClass() {
        factory = Validation.buildDefaultValidatorFactory();
    }

    @AfterAll
    static void tearDownClass() {
        factory.close();
    }

    private RagRedisBatchCircuitService configService(int failThreshold, int windowSeconds,
                                                      int openTimeoutSeconds, int halfOpenTestCount) {
        RagRedisBatchCircuitService service =
                new RagRedisBatchCircuitService(new MockEnvironment(), new RagRedisBatchCircuitValidator(factory.getValidator()));
        RagRedisBatchCircuitProperties properties = new RagRedisBatchCircuitProperties();
        properties.setEnableBatchCircuitLink(true);
        properties.setBatchFailThreshold(failThreshold);
        properties.setBatchWindowSeconds(windowSeconds);
        properties.setBatchOpenTimeoutSeconds(openTimeoutSeconds);
        properties.setBatchHalfOpenTestCount(halfOpenTestCount);
        assertThat(service.reload(properties, "test-setup")).isTrue();
        return service;
    }

    @Test
    @DisplayName("TC-BS1 初始状态 CLOSED 且允许批量提交")
    void initialStateIsClosed() {
        RagRedisBatchCircuitBreaker breaker = new RagRedisBatchCircuitBreaker(configService(3, 10, 30, 2));
        assertThat(breaker.state()).isEqualTo(RagCacheCircuitBreakerService.State.CLOSED);
        assertThat(breaker.isOpen()).isFalse();
        assertThat(breaker.allowBatch()).isTrue();
        assertThat(breaker.snapshot()).containsEntry("state", "CLOSED").containsEntry("enabled", true);
    }

    @Test
    @DisplayName("TC-BS2 窗口内失败未达阈值仍保持 CLOSED")
    void failuresBelowThresholdKeepClosed() {
        RagRedisBatchCircuitBreaker breaker = new RagRedisBatchCircuitBreaker(configService(3, 10, 30, 2));
        breaker.recordBatchFailure("test-1");
        breaker.recordBatchFailure("test-2");
        assertThat(breaker.state()).isEqualTo(RagCacheCircuitBreakerService.State.CLOSED);
        assertThat(breaker.snapshot()).containsEntry("windowFailures", 2).containsEntry("totalFailure", 2L);
    }

    @Test
    @DisplayName("TC-BS3 达到阈值打开并拒绝后续批量")
    void reachingThresholdOpensCircuit() {
        RagRedisBatchCircuitBreaker breaker = new RagRedisBatchCircuitBreaker(configService(3, 10, 30, 2));
        breaker.recordBatchFailure("test-1");
        breaker.recordBatchFailure("test-2");
        breaker.recordBatchFailure("test-3");
        assertThat(breaker.state()).isEqualTo(RagCacheCircuitBreakerService.State.OPEN);
        assertThat(breaker.isOpen()).isTrue();
        assertThat(breaker.allowBatch()).isFalse();
        assertThat(breaker.snapshot()).containsEntry("state", "OPEN").containsEntry("totalReject", 1L);
    }

    @Test
    @DisplayName("TC-BS4 等待期结束进入 HALF_OPEN 并限量放行")
    void waitPeriodLeadsToHalfOpenWithLimitedPermits() throws InterruptedException {
        RagRedisBatchCircuitBreaker breaker = new RagRedisBatchCircuitBreaker(configService(2, 10, 1, 2));
        breaker.recordBatchFailure("test-1");
        breaker.recordBatchFailure("test-2");
        assertThat(breaker.state()).isEqualTo(RagCacheCircuitBreakerService.State.OPEN);
        Thread.sleep(1_100L);
        assertThat(breaker.state()).isEqualTo(RagCacheCircuitBreakerService.State.HALF_OPEN);
        assertThat(breaker.allowBatch()).isTrue();
        assertThat(breaker.allowBatch()).isTrue();
        // 半开只放行 halfOpenTestCount=2 个试探批次，第 3 个必须拒绝
        assertThat(breaker.allowBatch()).isFalse();
    }

    @Test
    @DisplayName("TC-BS5 半开试探成功达到次数后闭合")
    void halfOpenSuccessClosesCircuit() throws InterruptedException {
        RagRedisBatchCircuitBreaker breaker = new RagRedisBatchCircuitBreaker(configService(2, 10, 1, 2));
        breaker.recordBatchFailure("test-1");
        breaker.recordBatchFailure("test-2");
        Thread.sleep(1_100L);
        assertThat(breaker.state()).isEqualTo(RagCacheCircuitBreakerService.State.HALF_OPEN);
        breaker.recordBatchSuccess();
        assertThat(breaker.state()).isEqualTo(RagCacheCircuitBreakerService.State.HALF_OPEN);
        breaker.recordBatchSuccess();
        assertThat(breaker.state()).isEqualTo(RagCacheCircuitBreakerService.State.CLOSED);
        assertThat(breaker.allowBatch()).isTrue();
    }

    @Test
    @DisplayName("TC-BS6 半开试探失败立即重新打开")
    void halfOpenFailureReopensCircuit() throws InterruptedException {
        RagRedisBatchCircuitBreaker breaker = new RagRedisBatchCircuitBreaker(configService(2, 10, 1, 2));
        breaker.recordBatchFailure("test-1");
        breaker.recordBatchFailure("test-2");
        Thread.sleep(1_100L);
        assertThat(breaker.state()).isEqualTo(RagCacheCircuitBreakerService.State.HALF_OPEN);
        breaker.recordBatchFailure("test-half-open");
        assertThat(breaker.state()).isEqualTo(RagCacheCircuitBreakerService.State.OPEN);
        assertThat(breaker.allowBatch()).isFalse();
    }

    @Test
    @DisplayName("TC-BS7 总开关关闭时只计数不熔断")
    void disabledSwitchNeverOpens() {
        RagRedisBatchCircuitService service = configService(2, 10, 30, 2);
        RagRedisBatchCircuitBreaker breaker = new RagRedisBatchCircuitBreaker(service);
        RagRedisBatchCircuitProperties disabled = new RagRedisBatchCircuitProperties();
        disabled.setEnableBatchCircuitLink(false);
        assertThat(service.reload(disabled, "disable")).isTrue();
        for (int i = 0; i < 10; i++) {
            breaker.recordBatchFailure("test-" + i);
        }
        assertThat(breaker.state()).isEqualTo(RagCacheCircuitBreakerService.State.CLOSED);
        assertThat(breaker.allowBatch()).isTrue();
    }

    @Test
    @DisplayName("TC-BS8 手工复位回到 CLOSED 并清空窗口")
    void resetReturnsToClosed() {
        RagRedisBatchCircuitBreaker breaker = new RagRedisBatchCircuitBreaker(configService(2, 10, 30, 2));
        breaker.recordBatchFailure("test-1");
        breaker.recordBatchFailure("test-2");
        assertThat(breaker.state()).isEqualTo(RagCacheCircuitBreakerService.State.OPEN);
        assertThat(breaker.reset("test-reset")).isEqualTo(RagCacheCircuitBreakerService.State.CLOSED);
        assertThat(breaker.snapshot()).containsEntry("windowFailures", 0).containsEntry("halfOpenPermits", 0);
        assertThat(breaker.allowBatch()).isTrue();
    }

    @Test
    @DisplayName("TC-BS9 状态序号映射 0/1/2")
    void stateOrdinalMapping() throws InterruptedException {
        RagRedisBatchCircuitBreaker breaker = new RagRedisBatchCircuitBreaker(configService(1, 10, 1, 1));
        assertThat(breaker.stateOrdinal()).isZero();
        breaker.recordBatchFailure("test-open");
        assertThat(breaker.stateOrdinal()).isEqualTo(1);
        Thread.sleep(1_100L);
        assertThat(breaker.stateOrdinal()).isEqualTo(2);
    }
}
