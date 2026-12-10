package com.enterprise.kb.cache.service;

import com.enterprise.kb.cache.config.RetrievalCacheSwitchProperties;
import com.enterprise.kb.common.cache.RetrievalCacheGate;
import com.enterprise.kb.common.metrics.MetricsProperties;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P6-04 任务 5.1】检索缓存全局开关用例。
 *
 * <p>锁定的关键语义：<b>配置只是启动初值，运行期以 Service 为准</b>；
 * 开关变更必须打点并可读回原因，否则看板上"命中率归零/延迟变高"无法归因到某次人为关闭。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("P6-04 任务5 检索缓存全局开关")
class RetrievalCacheSwitchServiceTest {

    private SimpleMeterRegistry meterRegistry;
    private RetrievalCacheSwitchProperties properties;
    private RetrievalCacheSwitchService service;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        new MetricsRegistry(meterRegistry, new MetricsProperties(), null);
        properties = new RetrievalCacheSwitchProperties();
        service = new RetrievalCacheSwitchService(properties);
    }

    @Test
    @DisplayName("TC-P604-C1 默认按配置开启：未切换时 isEnabled 跟随配置")
    void defaultFollowsConfiguration() {
        assertThat(service.isEnabled()).isTrue();
        assertThat(service.snapshot()).containsEntry("configuredDefault", true)
                .containsEntry("cacheEnabled", true)
                .containsEntry("switchCount", 0L);
    }

    @Test
    @DisplayName("TC-P604-C2 配置默认关闭时，启动即为关闭")
    void configuredOffStartsDisabled() {
        properties.setEnabled(false);

        RetrievalCacheSwitchService offService = new RetrievalCacheSwitchService(properties);

        assertThat(offService.isEnabled()).isFalse();
    }

    @Test
    @DisplayName("TC-P604-C3 运行期关闭：返回旧值、打点 off、快照记录原因")
    void disableAtRuntime() {
        boolean previous = service.setEnabled(false, "批量导入期间关闭缓存");

        assertThat(previous).isTrue();
        assertThat(service.isEnabled()).isFalse();
        assertThat(service.snapshot())
                .containsEntry("cacheEnabled", false)
                .containsEntry("lastReason", "批量导入期间关闭缓存")
                .containsEntry("switchCount", 1L);
        assertThat(meterRegistry.counter("app.rag.retrieval.cache_switch_total", "action", "off").count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("TC-P604-C4 再次开启：打点 on，且可在关闭后恢复")
    void enableAtRuntime() {
        service.setEnabled(false, "临时关闭");
        boolean previous = service.setEnabled(true, "导入完成");

        assertThat(previous).isFalse();
        assertThat(service.isEnabled()).isTrue();
        assertThat(meterRegistry.counter("app.rag.retrieval.cache_switch_total", "action", "on").count())
                .isEqualTo(1.0);
    }

    @AfterEach
    void tearDown() {
        RetrievalCacheGate.reset();
    }

    @Test
    @DisplayName("TC-P607-D18-04 开关变更同步到公共总闸：存储层立即可见，无需重启")
    void switchSyncsGlobalGate() {
        assertThat(service.isEnabled()).isTrue();
        assertThat(RetrievalCacheGate.isEnabled()).isTrue();

        service.setEnabled(false, "T-002 复现关闭缓存");
        assertThat(RetrievalCacheGate.isEnabled()).isFalse();

        service.setEnabled(true, "验证完成恢复");
        assertThat(RetrievalCacheGate.isEnabled()).isTrue();
    }

    @Test
    @DisplayName("TC-P607-D18-05 配置默认关闭时，首次读取即把总闸置为关闭")
    void configuredOffInitializesGate() {
        properties.setEnabled(false);
        RetrievalCacheSwitchService fresh = new RetrievalCacheSwitchService(properties);

        assertThat(fresh.isEnabled()).isFalse();
        assertThat(RetrievalCacheGate.isEnabled()).isFalse();
    }

    @Test
    @DisplayName("TC-P604-C5 原因为空时落成固定文案，避免审计里出现空白原因")
    void blankReasonFallsBack() {
        service.setEnabled(false, "  ");

        Map<String, Object> snapshot = service.snapshot();
        assertThat(snapshot.get("lastReason")).isEqualTo("未填写原因");
    }
}
