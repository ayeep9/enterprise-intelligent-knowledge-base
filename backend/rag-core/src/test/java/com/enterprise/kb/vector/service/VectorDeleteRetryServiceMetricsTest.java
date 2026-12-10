package com.enterprise.kb.vector.service;

import com.enterprise.kb.common.metrics.MetricsProperties;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.vector.config.VectorGcProperties;
import com.enterprise.kb.vector.mapper.VectorDeleteDeadLetterMapper;
import com.enterprise.kb.vector.store.VectorGcLockStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P6-03 任务 1.2】死信补偿任务的阶段指标用例。
 *
 * <p>补偿任务以前只在"补偿成功/失败"时打点，运维看不到"任务有没有跑"——
 * 锁没抢到、队列为空、执行抛错，三种情况在看板上都是静的，故障时无法区分
 * "没人触发"和"触发了但没活干"。这里锁定 phase 指标的存在与取值。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("P6-03 任务1.2 死信补偿阶段指标")
class VectorDeleteRetryServiceMetricsTest {

    private SimpleMeterRegistry meterRegistry;
    private VectorDeleteDeadLetterMapper deadLetterMapper;
    private VectorDeleteService vectorDeleteService;
    private VectorGcLockStore lockStore;
    private VectorGcProperties properties;
    private VectorDeleteRetryService service;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        new MetricsRegistry(meterRegistry, new MetricsProperties(), null);
        deadLetterMapper = mock(VectorDeleteDeadLetterMapper.class);
        vectorDeleteService = mock(VectorDeleteService.class);
        lockStore = mock(VectorGcLockStore.class);
        properties = new VectorGcProperties();
        service = new VectorDeleteRetryService(deadLetterMapper, vectorDeleteService, lockStore,
                properties, meterRegistry);
    }

    @Test
    @DisplayName("TC-P603-DL1 抢锁失败：记 lock_miss 并不查库（避免多实例重复补偿）")
    void lockMissRecordsPhase() {
        when(lockStore.tryLock(anyString(), any(Duration.class))).thenReturn(Optional.empty());

        int handled = service.retryPending();

        assertThat(handled).isZero();
        assertThat(compensationCount("lock_miss")).isEqualTo(1.0d);
        verify(deadLetterMapper, never()).selectList(any());
    }

    @Test
    @DisplayName("TC-P603-DL2 无待补偿记录：记 start+empty+finish 三段，时长指标有样本")
    void emptyQueueRecordsPhases() {
        when(lockStore.tryLock(anyString(), any(Duration.class))).thenReturn(Optional.of("token-1"));
        when(deadLetterMapper.selectList(any())).thenReturn(List.of());

        int handled = service.retryPending();

        assertThat(handled).isZero();
        assertThat(compensationCount("start")).isEqualTo(1.0d);
        assertThat(compensationCount("empty")).isEqualTo(1.0d);
        assertThat(compensationCount("finish")).isEqualTo(1.0d);
        assertThat(meterRegistry.getMeters().stream()
                .anyMatch(meter -> meter.getId().getName().contains("compensation_duration")))
                .as("补偿时长必须可观测，否则无法判断补偿是否变慢")
                .isTrue();
        verify(lockStore).release(properties.getRetryLockKey(), "token-1");
    }

    @Test
    @DisplayName("TC-P603-DL3 执行异常：记 error 段且锁仍然释放（不能把补偿锁泄漏）")
    void errorRecordsPhaseAndReleasesLock() {
        when(lockStore.tryLock(anyString(), any(Duration.class))).thenReturn(Optional.of("token-2"));
        when(deadLetterMapper.selectList(any())).thenThrow(new IllegalStateException("db down"));

        try {
            service.retryPending();
        } catch (RuntimeException expected) {
            // 允许把异常抛给调度器（便于日志与告警），但阶段指标与锁释放必须已完成
        }

        assertThat(compensationCount("error")).isEqualTo(1.0d);
        verify(lockStore).release(properties.getRetryLockKey(), "token-2");
    }

    /**
     * 读取指定 phase 的补偿计数。
     *
     * @param phase 阶段名
     * @return 计数值（未登记时为 0）
     */
    private double compensationCount(String phase) {
        return meterRegistry.getMeters().stream()
                .filter(meter -> meter.getId().getName().contains("compensation_total"))
                .filter(meter -> phase.equals(meter.getId().getTag("phase")))
                .mapToDouble(meter -> ((io.micrometer.core.instrument.Counter) meter).count())
                .findFirst()
                .orElse(0.0d);
    }
}
