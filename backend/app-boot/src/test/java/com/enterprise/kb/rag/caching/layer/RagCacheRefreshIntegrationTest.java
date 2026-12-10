package com.enterprise.kb.rag.caching.layer;

import org.junit.jupiter.api.BeforeAll;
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

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-20】缓存配置热刷新集成测试（模拟 Nacos 推送）。
 *
 * <p>用 {@link EnvironmentChangeEvent} 模拟 Nacos 配置下发：容器内注入一份可变的
 * {@link MapPropertySource}，推送时先改值再发事件，等价于 Spring Cloud 的真实刷新链路。</p>
 *
 * <p>注意：{@code @TestInstance(PER_CLASS)} 下整个类共享一个 Spring 上下文，
 * 属性源会在用例之间累积，因此每个用例只断言"本次推送"的增量语义。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.rag.cache.enabled=false",
        "kb.rag.cache.layer.enable=true",
        "kb.rag.cache.layer.layer=multi",
        "kb.rag.cache.layer.local-max-size=800",
        "kb.rag.cache.layer.local-ttl-ms=30000",
        "kb.rag.cache.layer.redis-ttl-ms=1800000",
        "kb.rag.cache.layer.redis-prefix=kb:rag:cache:it",
        "kb.rag.cache.layer.warmup-enable=false",
        "kb.rag.cache.layer.invalidate-strategy=ttl"
})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("P3-20 缓存配置热刷新（模拟 Nacos 推送）")
@org.junit.jupiter.api.Tag("integration")
class RagCacheRefreshIntegrationTest {

    @Autowired
    private ConfigurableEnvironment environment;

    @Autowired
    private RagCacheConfigService configService;

    @Autowired
    private ApplicationEventPublisher publisher;

    @Autowired
    private RagCacheRefreshListener listener;

    private final Map<String, Object> overrides = new LinkedHashMap<>();

    @BeforeAll
    void prepareSource() {
        environment.getPropertySources().addFirst(new MapPropertySource("p320-nacos-simulated", overrides));
    }

    /**
     * 模拟一次 Nacos 配置推送。
     *
     * @param values 变更的键值
     */
    private void push(Map<String, Object> values) {
        overrides.putAll(values);
        publisher.publishEvent(new EnvironmentChangeEvent(values.keySet()));
    }

    @Test
    @Order(1)
    @DisplayName("TC-I1：启动后监听器已注册，快照为 application 配置值")
    void listenerRegisteredAndSnapshotLoaded() {
        assertThat(listener).isNotNull();
        RagCacheConfig config = configService.getCurrentConfig();
        assertThat(config.effectiveMode()).isEqualTo(CacheLayerMode.MULTI);
        assertThat(config.localMaxSize()).isEqualTo(800);
        assertThat(config.redisPrefix()).isEqualTo("kb:rag:cache:it");
    }

    @Test
    @Order(2)
    @DisplayName("TC-I2：推送合法配置后热刷新生效，无需重启")
    void legalPushTakesEffect() {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("kb.rag.cache.layer.layer", "single");
        values.put("kb.rag.cache.layer.redis-ttl-ms", "600000");
        values.put("kb.rag.cache.layer.invalidate-strategy", "on-kb-update");
        push(values);

        RagCacheConfig config = configService.getCurrentConfig();
        assertThat(config.effectiveMode()).isEqualTo(CacheLayerMode.SINGLE);
        assertThat(config.redisTtlMs()).isEqualTo(600_000L);
        assertThat(config.effectiveInvalidateStrategy())
                .isEqualTo(RagCacheLayerProperties.InvalidateStrategy.ON_KB_UPDATE);
        assertThat(configService.view().get("refreshSuccessCount")).isEqualTo(1L);
    }

    @Test
    @Order(3)
    @DisplayName("TC-I3：推送非法配置被拒绝，快照保持不变")
    void illegalPushIsRejected() {
        RagCacheConfig before = configService.getCurrentConfig();
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("kb.rag.cache.layer.local-max-size", "0");
        push(values);

        RagCacheConfig after = configService.getCurrentConfig();
        assertThat(after.localMaxSize()).isEqualTo(before.localMaxSize());
        assertThat(after.effectiveMode()).isEqualTo(before.effectiveMode());
        assertThat(configService.view().get("refreshFailCount")).isEqualTo(1L);
        // 复原属性源：否则 0 会留在 overrides 里，把后续所有推送一起判非法
        overrides.put("kb.rag.cache.layer.local-max-size", "800");
    }

    @Test
    @Order(4)
    @DisplayName("TC-I4：只推一个键时其余键沿用上一版（不会被默认值覆盖）")
    void partialPushKeepsOtherKeys() {
        RagCacheConfig before = configService.getCurrentConfig();
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("kb.rag.cache.layer.local-ttl-ms", "45000");
        push(values);

        RagCacheConfig after = configService.getCurrentConfig();
        assertThat(after.localTtlMs()).isEqualTo(45_000L);
        assertThat(after.localMaxSize()).isEqualTo(before.localMaxSize());
        assertThat(after.redisTtlMs()).isEqualTo(before.redisTtlMs());
        assertThat(after.redisPrefix()).isEqualTo(before.redisPrefix());
    }

    @Test
    @Order(5)
    @DisplayName("TC-I5：与缓存前缀无关的配置变更不触发刷新")
    void unrelatedKeyDoesNotRefresh() {
        long successBefore = (Long) configService.view().get("refreshSuccessCount");
        long failBefore = (Long) configService.view().get("refreshFailCount");

        Map<String, Object> values = new LinkedHashMap<>();
        values.put("kb.rag.hybrid.enabled", "true");
        push(values);

        assertThat(configService.view().get("refreshSuccessCount")).isEqualTo(successBefore);
        assertThat(configService.view().get("refreshFailCount")).isEqualTo(failBefore);
    }

    @Test
    @Order(6)
    @DisplayName("TC-I6：view() 反映最新快照且不含凭据")
    void viewReflectsLatestSnapshot() {
        Map<String, Object> view = configService.view();
        assertThat(view.get("prefix")).isEqualTo("kb.rag.cache.layer");
        assertThat(view.get("localTtlMs")).isEqualTo(45_000L);
        assertThat(view.get("effectiveLayer")).isEqualTo("single");
        assertThat(view.keySet()).doesNotContain("password", "secret", "token");
    }
}
