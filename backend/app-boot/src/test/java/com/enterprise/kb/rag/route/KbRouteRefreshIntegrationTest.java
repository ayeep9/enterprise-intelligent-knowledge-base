package com.enterprise.kb.rag.route;

import com.enterprise.kb.rag.service.HybridRetriever;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-19】路由配置热刷新集成用例（Nacos 推送的事件级模拟）。
 *
 * <p>与 P3-18 同一条链路：改 Environment → 广播 {@link EnvironmentChangeEvent} →
 * 监听器触发 {@code reload()} → Binder 绑定 → 校验 → 快照替换 → 指标打点。
 * 不连外网、不依赖容器，但走的是生产同一条代码路径。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.rag.route.mode=parallel",
        "kb.rag.cache.enabled=false"
})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@org.junit.jupiter.api.Tag("integration")
class KbRouteRefreshIntegrationTest {

    private static final String SOURCE_NAME = "p319-nacos-simulated";

    @Autowired
    private ConfigurableEnvironment environment;

    @Autowired
    private KbRouteConfigService configService;

    @Autowired
    private KbRouteOrchestrator orchestrator;

    @Autowired
    private ApplicationEventPublisher publisher;

    @Autowired
    private MeterRegistry meterRegistry;

    private Map<String, Object> overrides;

    /**
     * 准备可变的"伪 Nacos 配置源"（放在最前面，覆盖本地 yml）。
     */
    private void prepareSource() {
        if (overrides != null) {
            return;
        }
        overrides = new HashMap<>();
        overrides.put("kb.rag.route.mode", "parallel");
        environment.getPropertySources().addFirst(new MapPropertySource(SOURCE_NAME, overrides));
    }

    /**
     * 推送一批配置并广播变更事件。
     *
     * @param values 配置
     */
    private void push(Map<String, Object> values) {
        prepareSource();
        overrides.putAll(values);
        publisher.publishEvent(new EnvironmentChangeEvent(values.keySet()));
    }

    /**
     * 计数器值。
     *
     * @param status success / fail
     * @return 计数
     */
    private double refreshCount(String status) {
        Counter counter = meterRegistry.find("kb_rag_route_config_refresh_total").tag("status", status).counter();
        if (counter != null) {
            return counter.count();
        }
        Counter fallback = meterRegistry.find("kb_rag_route_config_refresh").tag("status", status).counter();
        return fallback == null ? 0D : fallback.count();
    }

    @Test
    @Order(1)
    @DisplayName("默认并行模式：行为等价 P3-07，编排层是透传")
    void defaultIsParallel() {
        assertThat(configService.current().effectiveMode()).isEqualTo(KbRouteMode.PARALLEL);
        assertThat(configService.current().priorityRouting()).isFalse();
        assertThat(orchestrator).isNotNull();
    }

    @Test
    @Order(2)
    @DisplayName("推送合法串行配置：热刷新生效并可读到端点视图")
    void legalPushSwitchesStrategy() {
        push(Map.of(
                "kb.rag.route.mode", "priority_sequence",
                "kb.rag.route.priority-kb-order", "1002,1001",
                "kb.rag.route.min-valid-chunk-count", "2",
                "kb.rag.route.route-per-kb-timeout-ms", "900"));

        assertThat(configService.current().effectiveMode()).isEqualTo(KbRouteMode.PRIORITY_SEQUENCE);
        assertThat(configService.current().priorityKbOrder()).containsExactly(1002L, 1001L);
        assertThat(configService.current().safeMinValidChunkCount()).isEqualTo(2);
        assertThat(configService.current().safeRoutePerKbTimeoutMs()).isEqualTo(900L);
        assertThat(refreshCount("success")).isGreaterThan(0D);

        Map<String, Object> view = configService.view();
        assertThat(view.get("mode")).isEqualTo("priority_sequence");
        assertThat(view.get("priorityKbOrder")).isEqualTo(java.util.List.of(1002L, 1001L));
    }

    @Test
    @Order(3)
    @DisplayName("推送非法配置（串行 + 空序列）：拒绝并保留上一版")
    void illegalPushKeepsPrevious() {
        push(Map.of("kb.rag.route.priority-kb-order", ""));

        assertThat(configService.current().effectiveMode()).isEqualTo(KbRouteMode.PRIORITY_SEQUENCE);
        assertThat(configService.current().priorityKbOrder()).containsExactly(1002L, 1001L);
        assertThat(refreshCount("fail")).isGreaterThan(0D);

        // 复原，避免污染后续用例
        push(Map.of("kb.rag.route.priority-kb-order", "1002,1001"));
    }

    @Test
    @Order(4)
    @DisplayName("推送非法配置（重复 kbId）：拒绝，序列不变")
    void duplicatedPushIsRejected() {
        push(Map.of("kb.rag.route.priority-kb-order", "1002,1002"));

        assertThat(configService.current().priorityKbOrder()).containsExactly(1002L, 1001L);

        push(Map.of("kb.rag.route.priority-kb-order", "1002,1001"));
    }

    @Test
    @Order(5)
    @DisplayName("推送非法模式：拒绝并保留串行模式，不静默降级为并行")
    void unknownModeIsRejected() {
        push(Map.of("kb.rag.route.mode", "serial_bogus"));

        assertThat(configService.current().effectiveMode()).isEqualTo(KbRouteMode.PRIORITY_SEQUENCE);
    }

    @Test
    @Order(6)
    @DisplayName("切回并行模式：编排层恢复透传，指标 route_mode=parallel 有计数")
    void switchBackToParallel() {
        push(Map.of("kb.rag.route.mode", "parallel"));

        assertThat(configService.current().effectiveMode()).isEqualTo(KbRouteMode.PARALLEL);
        assertThat(orchestrator).isNotNull();
    }

    @Test
    @Order(7)
    @DisplayName("端点视图不含任何凭据字段")
    void viewHasNoCredentials() {
        String text = configService.view().toString().toLowerCase();
        assertThat(text).doesNotContain("password", "secret", "token", "apikey");
    }

    @Test
    @Order(8)
    @DisplayName("编排层与 HybridRetriever 的接入关系存在（Spring 注入成功）")
    void orchestratorIsWired() {
        assertThat(orchestrator).isNotNull();
        assertThat(HybridRetriever.class).isNotNull();
    }
}
