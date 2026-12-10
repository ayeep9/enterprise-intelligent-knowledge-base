package com.enterprise.kb.rag.caching.layer;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-20】分层缓存快照服务单测。
 *
 * <p>主线：①启动期从 Environment 读真实值（不能读到 @RefreshScope 未绑定代理）；
 * ②合法刷新立即生效；③非法刷新<b>保留上一版快照</b>（一次误推不能把线上配置清空）；
 * ④Nacos 只推部分键时其余键沿用上一版。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-20 分层缓存快照服务")
@org.junit.jupiter.api.Tag("unit")
class RagCacheConfigServiceTest {

    private static ValidatorFactory factory;

    private static RagCacheConfigValidator validator;

    private MockEnvironment environment;

    private SimpleMeterRegistry registry;

    @BeforeAll
    static void setUpValidator() {
        factory = Validation.buildDefaultValidatorFactory();
        validator = new RagCacheConfigValidator(factory.getValidator());
    }

    @AfterAll
    static void tearDown() {
        if (factory != null) {
            factory.close();
        }
    }

    @BeforeEach
    void setUp() {
        environment = new MockEnvironment();
        registry = new SimpleMeterRegistry();
    }

    /**
     * 构造被测服务（Environment 已就绪）。
     *
     * @return 服务实例
     */
    private RagCacheConfigService newService() {
        return new RagCacheConfigService(environment, validator);
    }

    @Test
    @DisplayName("TC-S1：启动期从 Environment 读真实值（不是全 0 的未绑定代理）")
    void startupReadsEnvironmentValues() {
        environment.setProperty("kb.rag.cache.layer.enable", "true");
        environment.setProperty("kb.rag.cache.layer.layer", "single");
        environment.setProperty("kb.rag.cache.layer.local-max-size", "321");
        environment.setProperty("kb.rag.cache.layer.redis-ttl-ms", "1800000");
        environment.setProperty("kb.rag.cache.layer.redis-prefix", "kb:rag:cache:boot");

        RagCacheConfig config = newService().getCurrentConfig();
        assertThat(config.localMaxSize()).isEqualTo(321);
        assertThat(config.redisTtlMs()).isEqualTo(1_800_000L);
        assertThat(config.redisPrefix()).isEqualTo("kb:rag:cache:boot");
        assertThat(config.effectiveMode()).isEqualTo(CacheLayerMode.SINGLE);
    }

    @Test
    @DisplayName("TC-S2：未配置时默认 multi + 默认 TTL/容量")
    void defaultIsMulti() {
        RagCacheConfig config = newService().getCurrentConfig();
        assertThat(config.enable()).isTrue();
        assertThat(config.effectiveMode()).isEqualTo(CacheLayerMode.MULTI);
        assertThat(config.safeLocalMaxSize()).isEqualTo(RagCacheLayerProperties.DEFAULT_LOCAL_MAX_SIZE);
        assertThat(config.safeRedisTtlMs()).isEqualTo(RagCacheLayerProperties.DEFAULT_REDIS_TTL_MS);
    }

    @Test
    @DisplayName("TC-S3：合法配置刷新立即生效且 success 计数 +1")
    void legalReloadTakesEffect() {
        RagCacheConfigService service = newService();
        RagCacheLayerProperties candidate = new RagCacheLayerProperties();
        candidate.setLayer("single");
        candidate.setLocalMaxSize(250);
        candidate.setRedisTtlMs(900_000L);
        candidate.setInvalidateStrategy("manual");

        assertThat(service.reload(candidate)).isTrue();
        RagCacheConfig config = service.getCurrentConfig();
        assertThat(config.effectiveMode()).isEqualTo(CacheLayerMode.SINGLE);
        assertThat(config.localMaxSize()).isEqualTo(250);
        assertThat(config.effectiveInvalidateStrategy())
                .isEqualTo(RagCacheLayerProperties.InvalidateStrategy.MANUAL);
        assertThat(service.view().get("refreshSuccessCount")).isEqualTo(1L);
    }

    @Test
    @DisplayName("TC-S4：非法配置刷新被拒绝，保留上一版快照且 fail 计数 +1")
    void illegalReloadKeepsPreviousSnapshot() {
        RagCacheConfigService service = newService();
        RagCacheLayerProperties good = new RagCacheLayerProperties();
        good.setLocalMaxSize(777);
        assertThat(service.reload(good)).isTrue();

        RagCacheLayerProperties bad = new RagCacheLayerProperties();
        bad.setLocalMaxSize(0);
        assertThat(service.reload(bad)).isFalse();
        assertThat(service.getCurrentConfig().localMaxSize()).isEqualTo(777);
        assertThat(service.view().get("refreshFailCount")).isEqualTo(1L);
        assertThat(service.view().get("lastRefreshResult")).isEqualTo("fail");
    }

    @Test
    @DisplayName("TC-S5：Nacos 只推一个键时其余键沿用上一版（不能悄悄打回默认值）")
    void partialPushKeepsPreviousValues() {
        RagCacheConfigService service = newService();
        environment.setProperty("kb.rag.cache.layer.redis-prefix", "kb:rag:cache:base");
        environment.setProperty("kb.rag.cache.layer.local-max-size", "512");
        assertThat(service.reloadFromEnvironment("first")).isTrue();
        assertThat(service.getCurrentConfig().localMaxSize()).isEqualTo(512);

        // 只推一个键：容量应保持 512，prefix 也保持
        environment.setProperty("kb.rag.cache.layer.local-ttl-ms", "5000");
        assertThat(service.reloadFromEnvironment("partial")).isTrue();
        RagCacheConfig config = service.getCurrentConfig();
        assertThat(config.localMaxSize()).isEqualTo(512);
        assertThat(config.redisPrefix()).isEqualTo("kb:rag:cache:base");
        assertThat(config.localTtlMs()).isEqualTo(5_000L);
    }

    @Test
    @DisplayName("TC-S6：绑定失败（类型写错）走失败分支，不覆盖旧快照")
    void bindFailureKeepsPreviousSnapshot() {
        RagCacheConfigService service = newService();
        service.reload(withSize(600));
        assertThat(service.getCurrentConfig().localMaxSize()).isEqualTo(600);

        environment.setProperty("kb.rag.cache.layer.local-max-size", "abc");
        assertThat(service.reloadFromEnvironment("broken")).isFalse();
        assertThat(service.getCurrentConfig().localMaxSize()).isEqualTo(600);
        assertThat(service.view().get("refreshFailCount")).isEqualTo(1L);
    }

    @Test
    @DisplayName("TC-S7：view() 字段齐全且不含任何凭据")
    void viewExposesAllFields() {
        Map<String, Object> view = newService().view();
        assertThat(view).containsKeys("prefix", "enable", "layer", "effectiveLayer", "localCaching",
                "redisCaching", "localMaxSize", "localTtlMs", "redisTtlMs", "redisPrefix", "warmupEnable",
                "warmupBatchSize", "invalidateStrategy", "hitPenalty", "cacheExcludeScore",
                "cacheExcludeKbIds", "loadedAt", "refreshSuccessCount", "refreshFailCount",
                "lastRefreshResult", "lastRefreshTime");
        assertThat(view.get("prefix")).isEqualTo("kb.rag.cache.layer");
        assertThat(view.values()).noneMatch(value -> String.valueOf(value).toLowerCase().contains("password"));
        assertThat(view.get("lastRefreshResult")).isEqualTo("启动加载");
    }

    @Test
    @DisplayName("TC-S8：总开关关闭时两层都关闭（退化回 P3-02 单层链路）")
    void disabledSwitchTurnsOffBothLayers() {
        RagCacheConfigService service = newService();
        RagCacheLayerProperties candidate = new RagCacheLayerProperties();
        candidate.setEnable(false);
        assertThat(service.reload(candidate)).isTrue();
        RagCacheConfig config = service.getCurrentConfig();
        assertThat(config.effectiveMode()).isEqualTo(CacheLayerMode.SINGLE);
        assertThat(config.localCaching()).isFalse();
        assertThat(config.redisCaching()).isFalse();
        assertThat(service.view().get("effectiveLayer")).isEqualTo("single");
    }

    @Test
    @DisplayName("TC-S9：排除库列表与分数阈值随刷新生效")
    void excludeRulesTakeEffect() {
        RagCacheConfigService service = newService();
        RagCacheLayerProperties candidate = new RagCacheLayerProperties();
        candidate.setCacheExcludeScore(0.35D);
        candidate.setCacheExcludeKbIds(new java.util.ArrayList<>(List.of(9001L, 9002L)));
        assertThat(service.reload(candidate)).isTrue();
        RagCacheConfig config = service.getCurrentConfig();
        assertThat(config.excludeKbIds()).containsExactly(9001L, 9002L);
        assertThat(config.safeCacheExcludeScore()).isEqualTo(0.35D);
    }

    /**
     * 构造一个只改了容量的合法候选配置。
     *
     * @param size 容量
     * @return 候选配置
     */
    private RagCacheLayerProperties withSize(int size) {
        RagCacheLayerProperties properties = new RagCacheLayerProperties();
        properties.setLocalMaxSize(size);
        return properties;
    }
}
