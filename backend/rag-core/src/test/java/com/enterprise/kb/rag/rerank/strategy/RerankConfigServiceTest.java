package com.enterprise.kb.rag.rerank.strategy;

import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.mock.env.MockEnvironment;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 【P3-18】重排配置快照服务单测。
 *
 * <p>三条主线：①启动期从 Environment 取真实值（绕过 @RefreshScope 代理陷阱）；
 * ②合法推送立即生效；③非法推送被拒后<b>继续沿用旧快照</b>，不能改成 NONE，
 * 也不能把上一版弄丢。</p>
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class RerankConfigServiceTest {

    private static ValidatorFactory factory;

    private MockEnvironment environment;

    private SimpleMeterRegistry registry;

    private RagRetrievalMetrics metrics;

    @BeforeAll
    static void setUpValidator() {
        factory = Validation.buildDefaultValidatorFactory();
    }

    @AfterAll
    static void tearDownValidator() {
        if (factory != null) {
            factory.close();
        }
    }

    @BeforeEach
    void setUp() {
        environment = new MockEnvironment();
        registry = new SimpleMeterRegistry();
        metrics = new RagRetrievalMetrics(registry);
    }

    /**
     * 计数器当前值（用基础名 + 完整名各查一次：不同 registry 对 _total 后缀处理不同）。
     *
     * @param status success / fail
     * @return 计数
     */
    private double counter(String status) {
        Counter found = registry.find("kb_rag_rerank_config_refresh_total").tag("status", status).counter();
        return found == null ? 0D : found.count();
    }

    private RerankConfigService service() {
        return new RerankConfigService(environment, new RerankConfigValidator(factory.getValidator()), metrics);
    }

    @Test
    @DisplayName("启动期快照直接取 Environment 的值（不是代理对象里的 0）")
    void initialSnapshotReadsEnvironment() {
        environment.setProperty("kb.rag.rerank-strategy.enabled", "true");
        environment.setProperty("kb.rag.rerank-strategy.strategy", "score_weight");
        environment.setProperty("kb.rag.rerank-strategy.model-timeout-ms", "1200");
        environment.setProperty("kb.rag.rerank-strategy.vector-weight", "0.6");
        environment.setProperty("kb.rag.rerank-strategy.keyword-weight", "0.3");
        environment.setProperty("kb.rag.rerank-strategy.rrf-weight", "0.1");

        RerankConfig config = service().current();

        assertThat(config.enabled()).isTrue();
        assertThat(config.effectiveStrategy()).isEqualTo(RerankStrategy.SCORE_WEIGHT);
        assertThat(config.modelTimeoutMs()).isEqualTo(1200L);
        assertThat(config.vectorWeight()).isEqualTo(0.6D);
        assertThat(config.weightSum()).isCloseTo(1.0D, org.assertj.core.data.Offset.offset(1e-9));
    }

    @Test
    @DisplayName("启动期配置非法：回落出厂默认（关闭重排）并记 fail")
    void illegalInitialConfigFallsBackToDefaults() {
        environment.setProperty("kb.rag.rerank-strategy.enabled", "true");
        environment.setProperty("kb.rag.rerank-strategy.strategy", "score_weight");
        environment.setProperty("kb.rag.rerank-strategy.model-timeout-ms", "0");

        RerankConfigService service = service();

        assertThat(service.current().enabled()).isFalse();
        assertThat(service.current().modelTimeoutMs()).isEqualTo(RerankProperties.DEFAULT_MODEL_TIMEOUT_MS);
        assertThat(counter("fail")).isGreaterThan(0D);
    }

    @Test
    @DisplayName("合法推送：快照替换、策略跟随、记 success")
    void legalReloadTakesEffect() {
        RerankConfigService service = service();
        assertThat(service.current().effectiveStrategy()).isEqualTo(RerankStrategy.NONE);

        environment.setProperty("kb.rag.rerank-strategy.enabled", "true");
        environment.setProperty("kb.rag.rerank-strategy.strategy", "model_rerank");
        environment.setProperty("kb.rag.rerank-strategy.model-timeout-ms", "900");

        boolean accepted = service.reload("nacos-push");

        assertThat(accepted).isTrue();
        assertThat(service.current().effectiveStrategy()).isEqualTo(RerankStrategy.MODEL_RERANK);
        assertThat(service.current().modelTimeoutMs()).isEqualTo(900L);
        assertThat(counter("success")).isEqualTo(1D);
    }

    @Test
    @DisplayName("非法推送：拒绝生效、保留上一版、记 fail、不改成 NONE")
    void illegalReloadKeepsPreviousSnapshot() {
        environment.setProperty("kb.rag.rerank-strategy.enabled", "true");
        environment.setProperty("kb.rag.rerank-strategy.strategy", "score_weight");
        environment.setProperty("kb.rag.rerank-strategy.model-timeout-ms", "1000");
        RerankConfigService service = service();
        assertThat(service.current().effectiveStrategy()).isEqualTo(RerankStrategy.SCORE_WEIGHT);

        // 运维把超时写成了 0（典型手滑）
        environment.setProperty("kb.rag.rerank-strategy.model-timeout-ms", "0");

        boolean accepted = service.reload("nacos-push");

        assertThat(accepted).isFalse();
        assertThat(service.current().effectiveStrategy()).isEqualTo(RerankStrategy.SCORE_WEIGHT);
        assertThat(service.current().modelTimeoutMs()).isEqualTo(1000L);
        assertThat(counter("fail")).isEqualTo(1D);
    }

    @Test
    @DisplayName("非法策略串推送：拒绝，且不会静默降级成 none")
    void illegalStrategyReloadRejected() {
        RerankConfigService service = service();
        environment.setProperty("kb.rag.rerank-strategy.enabled", "true");
        environment.setProperty("kb.rag.rerank-strategy.strategy", "bogus_strategy");

        assertThat(service.reload("nacos-push")).isFalse();
        assertThat(service.current().enabled()).isFalse();
        assertThat(service.current().effectiveStrategy()).isEqualTo(RerankStrategy.NONE);
    }

    @Test
    @DisplayName("只推一个字段：其余字段沿用上一版（Nacos 增量配置常见形态）")
    void partialReloadKeepsOtherFields() {
        environment.setProperty("kb.rag.rerank-strategy.enabled", "true");
        environment.setProperty("kb.rag.rerank-strategy.strategy", "score_weight");
        environment.setProperty("kb.rag.rerank-strategy.vector-weight", "0.4");
        environment.setProperty("kb.rag.rerank-strategy.keyword-weight", "0.4");
        environment.setProperty("kb.rag.rerank-strategy.rrf-weight", "0.2");
        RerankConfigService service = service();

        environment.setProperty("kb.rag.rerank-strategy.vector-weight", "0.8");
        assertThat(service.reload("nacos-push")).isTrue();

        assertThat(service.current().vectorWeight()).isEqualTo(0.8D);
        assertThat(service.current().keywordWeight()).isEqualTo(0.4D);
        assertThat(service.current().effectiveStrategy()).isEqualTo(RerankStrategy.SCORE_WEIGHT);
    }

    @Test
    @DisplayName("类型写错（超时=abc）走绑定失败分支：拒绝生效、保留旧值")
    void malformedBindingKeepsPreviousSnapshot() {
        RerankConfigService service = service();
        RerankConfig before = service.current();

        environment.setProperty("kb.rag.rerank-strategy.model-timeout-ms", "abc");

        assertThat(service.reload("nacos-push")).isFalse();
        assertThat(service.current().modelTimeoutMs()).isEqualTo(before.modelTimeoutMs());
        assertThat(counter("success")).isZero();
    }

    @Test
    @DisplayName("只读视图：字段齐全、不含凭据、刷新计数正确")
    void viewExposesSnapshotWithoutSecrets() {
        RerankConfigService service = service();
        environment.setProperty("kb.rag.rerank-strategy.enabled", "true");
        environment.setProperty("kb.rag.rerank-strategy.strategy", "score_weight");
        service.reload("nacos-push");

        Map<String, Object> view = service.view();

        assertThat(view).containsKeys("enabled", "strategy", "effectiveStrategy", "modelTimeoutMs",
                "vectorWeight", "keywordWeight", "rrfWeight", "weightSum", "maxRerankTopN",
                "modelBatchSize", "refreshSuccessCount", "refreshFailCount");
        assertThat(view.values()).noneMatch(value -> value instanceof String text
                && (text.toLowerCase().contains("apikey") || text.contains("Bearer")));
        assertThat(view.get("refreshSuccessCount")).isEqualTo(1L);
        assertThat(counter("success") + counter("fail")).isGreaterThan(0D);
    }
}
