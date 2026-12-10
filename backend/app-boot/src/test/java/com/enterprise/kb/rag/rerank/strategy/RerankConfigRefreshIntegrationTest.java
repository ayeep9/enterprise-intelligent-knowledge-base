package com.enterprise.kb.rag.rerank.strategy;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.junit.jupiter.api.TestInstance;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-18】重排配置热刷新集成用例（Nacos 推送的事件级模拟）。
 *
 * <p><b>为什么用"改 Environment + 发 EnvironmentChangeEvent"来模拟 Nacos</b>：
 * Nacos 的配置推送最终就是落到 Spring 的 Environment 上并广播
 * {@link EnvironmentChangeEvent}，这正是 {@code @RefreshScope} 与我们的监听器
 * 唯一依赖的契约。这样验证不依赖外网与容器，但走的仍是生产同一条链路
 * （Binder 绑定 → 校验 → 快照替换 → 工厂取策略 → 指标打点）。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.rag.rerank-strategy.enabled=false",
        "kb.rag.rerank-strategy.strategy=none",
        "kb.rag.rerank-strategy.model-timeout-ms=1500",
        "kb.rag.cache.enabled=false"
})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@org.junit.jupiter.api.Tag("integration")
class RerankConfigRefreshIntegrationTest {

    private static final String SOURCE_NAME = "p318-nacos-simulated";

    @Autowired
    private ConfigurableEnvironment environment;

    @Autowired
    private RerankConfigService configService;

    @Autowired
    private RerankStrategyFactory factory;

    @Autowired
    private ApplicationEventPublisher publisher;

    @Autowired
    private MeterRegistry meterRegistry;

    private Map<String, Object> overrides;

    /**
     * 准备好可变的"伪 Nacos 配置源"（放在最前面，覆盖本地 yml）。
     */
    private void prepareSource() {
        if (overrides != null) {
            return;
        }
        overrides = new HashMap<>();
        overrides.put("kb.rag.rerank-strategy.enabled", "false");
        overrides.put("kb.rag.rerank-strategy.strategy", "none");
        environment.getPropertySources().addFirst(new MapPropertySource(SOURCE_NAME, overrides));
    }

    private void push(Map<String, Object> values) {
        prepareSource();
        overrides.putAll(values);
        publisher.publishEvent(new EnvironmentChangeEvent(values.keySet()));
    }

    @Test
    @Order(1)
    @DisplayName("默认关闭：工厂无实现、流水线旁路，等价 P3-16")
    void defaultDisabledEqualsP316() {
        assertThat(configService.current().enabled()).isFalse();
        assertThat(configService.current().effectiveStrategy()).isEqualTo(RerankStrategy.NONE);
        assertThat(factory.active()).isFalse();
        // NONE 策略由 NoOpRerankService 承接：resolve 有值但 active=false，流水线直接旁路
        assertThat(factory.resolve().orElseThrow().strategy()).isEqualTo(RerankStrategy.NONE);
    }

    @Test
    @Order(2)
    @DisplayName("推送合法配置：NONE → score_weight 动态生效，指标记 success")
    void pushLegalConfigSwitchesStrategy() {
        double before = successCount();

        push(Map.of(
                "kb.rag.rerank-strategy.enabled", "true",
                "kb.rag.rerank-strategy.strategy", "score_weight",
                "kb.rag.rerank-strategy.vector-weight", "0.7",
                "kb.rag.rerank-strategy.keyword-weight", "0.2",
                "kb.rag.rerank-strategy.rrf-weight", "0.1"));

        assertThat(configService.current().enabled()).isTrue();
        assertThat(configService.current().effectiveStrategy()).isEqualTo(RerankStrategy.SCORE_WEIGHT);
        assertThat(factory.active()).isTrue();
        assertThat(factory.resolve()).isPresent();
        assertThat(factory.resolve().orElseThrow().strategy()).isEqualTo(RerankStrategy.SCORE_WEIGHT);
        assertThat(successCount()).isGreaterThan(before);
    }

    @Test
    @Order(3)
    @DisplayName("推送非法配置（超时=0）：拒绝生效、保留 score_weight、指标记 fail")
    void pushIllegalConfigKeepsPrevious() {
        double failBefore = failCount();

        push(Map.of("kb.rag.rerank-strategy.model-timeout-ms", "0"));

        assertThat(configService.current().effectiveStrategy()).isEqualTo(RerankStrategy.SCORE_WEIGHT);
        assertThat(configService.current().modelTimeoutMs()).isPositive();
        assertThat(failCount()).isGreaterThan(failBefore);

        // 复原超时值：否则后续用例推策略时仍会因"超时=0"被整体拒绝（用例间共享 Environment）
        overrides.put("kb.rag.rerank-strategy.model-timeout-ms", "1500");
    }

    @Test
    @Order(4)
    @DisplayName("推送非法策略串：拒绝，且不会静默降级成 none")
    void pushIllegalStrategyRejected() {
        push(Map.of("kb.rag.rerank-strategy.strategy", "bogus_strategy"));

        assertThat(configService.current().effectiveStrategy()).isEqualTo(RerankStrategy.SCORE_WEIGHT);
        assertThat(factory.resolve().orElseThrow().strategy()).isEqualTo(RerankStrategy.SCORE_WEIGHT);
    }

    @Test
    @Order(5)
    @DisplayName("再推合法的 model_rerank：策略继续跟随（热切换不重启）")
    void pushModelRerankSwitchesAgain() {
        push(Map.of("kb.rag.rerank-strategy.strategy", "model_rerank"));

        assertThat(configService.current().effectiveStrategy()).isEqualTo(RerankStrategy.MODEL_RERANK);
        assertThat(factory.resolve().orElseThrow().strategy()).isEqualTo(RerankStrategy.MODEL_RERANK);
    }

    @Test
    @Order(6)
    @DisplayName("只读视图可用且不含任何凭据")
    void viewHasNoSecret() {
        Map<String, Object> view = configService.view();

        assertThat(view).containsEntry("prefix", "kb.rag.rerank-strategy");
        assertThat(view.values()).noneMatch(value -> value instanceof String text
                && (text.contains("Bearer") || text.toLowerCase().contains("apikey")));
    }

    /**
     * 计数器当前值：尚未注册（还没发生过刷新）时按 0 处理。
     *
     * <p>两种命名都要兼容：{@code SimpleMeterRegistry} 原样保留
     * {@code kb_rag_rerank_config_refresh_total}，而 Prometheus 采集端会把
     * {@code _total} 后缀去掉，Micrometer 注册表里认的是不带后缀的名字。</p>
     *
     * @param status success / fail
     * @return 计数
     */
    private double counter(String status) {
        Counter counter = meterRegistry.find("kb_rag_rerank_config_refresh_total").tag("status", status).counter();
        if (counter == null) {
            counter = meterRegistry.find("kb_rag_rerank_config_refresh").tag("status", status).counter();
        }
        return counter == null ? 0D : counter.count();
    }

    private double successCount() {
        return counter("success");
    }

    private double failCount() {
        return counter("fail");
    }
}
