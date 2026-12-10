package com.enterprise.kb.rag.redis;

import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.mock.env.MockEnvironment;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 【P3-24】批量读穿透的端到端验证：用「连接工厂必抛异常」的模板证明命中预取时根本不触达 Redis。
 *
 * <p>思路：{@link RagRedisTimeoutStringRedisTemplate} 的所有真实读写最终都会调用
 * {@code RedisConnectionFactory#getConnection()}，因此把工厂 mock 成抛
 * {@code IllegalStateException("redis down")}：
 * <ul>
 *   <li>命中预取 → 返回本地值或 null，且不抛异常 → 证明没有触达 Redis；</li>
 *   <li>未命中/未开启上下文/被 skip → 抛异常 → 证明原 P3-23 通道仍然生效、没有被改写。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class RagRedisPipelineIntegrationTest {

    private static final String KEY = "kb:rag:rewrite:cfg:2";
    private static final String VALUE = "{\"enabled\":true,\"complexThreshold\":3}";

    private static ValidatorFactory factory;

    private RagRedisTimeoutStringRedisTemplate template;
    private RagRedisTimeoutWrapper wrapper;

    @BeforeAll
    static void setUpClass() {
        factory = Validation.buildDefaultValidatorFactory();
    }

    @AfterAll
    static void tearDownClass() {
        factory.close();
    }

    @BeforeEach
    void setUp() {
        RagRedisGlobalTimeoutService configService = new RagRedisGlobalTimeoutService(
                new MockEnvironment()
                        .withProperty("kb.rag.redis.global.enable-global-timeout", "true")
                        .withProperty("kb.rag.redis.global.default-op-timeout-ms", "200")
                        .withProperty("kb.rag.redis.global.log-warn-threshold-ms", "100"),
                new RagRedisGlobalTimeoutValidator(factory.getValidator()));
        wrapper = new RagRedisTimeoutWrapper(configService);

        RedisConnectionFactory connectionFactory = mock(RedisConnectionFactory.class);
        when(connectionFactory.getConnection()).thenThrow(new IllegalStateException("redis down"));
        template = new RagRedisTimeoutStringRedisTemplate(connectionFactory, wrapper);
    }

    @AfterEach
    void tearDown() {
        RagRedisBatchContext.close();
    }

    @Test
    @DisplayName("TC-P1 命中预取：直接返回本地值，完全绕过 Redis 连接")
    void coveredKeyIsServedLocally() {
        RagRedisBatchContext context = RagRedisBatchContext.open("trace-p1");
        Map<String, String> values = new LinkedHashMap<>();
        values.put(KEY, VALUE);
        context.recordPrefetch(values, 3L);

        String actual = template.opsForValue().get(KEY);

        assertThat(actual).isEqualTo(VALUE);
        assertThat(wrapper.stats().get("totalSuccess")).isEqualTo(0L);
    }

    @Test
    @DisplayName("TC-P2 预取确认为空：返回 null，同样不触达 Redis")
    void coveredKeyWithNullValueReturnsNull() {
        RagRedisBatchContext context = RagRedisBatchContext.open("trace-p2");
        Map<String, String> values = new LinkedHashMap<>();
        values.put(KEY, null);
        context.recordPrefetch(values, 3L);

        String actual = template.opsForValue().get(KEY);

        assertThat(actual).isNull();
        assertThat(wrapper.stats().get("totalSuccess")).isEqualTo(0L);
    }

    @Test
    @DisplayName("TC-P3 无请求上下文：走真实通道（连接失败即抛异常，证明未改动原逻辑）")
    void withoutContextFallsBackToRealChannel() {
        assertThatThrownBy(() -> template.opsForValue().get(KEY))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("redis down");
    }

    @Test
    @DisplayName("TC-P4 上下文被 skip 标记：即使 key 已预取也回源（兼容缓存熔断/suppress 场景）")
    void skippedContextFallsBackToRealChannel() {
        RagRedisBatchContext context = RagRedisBatchContext.open("trace-p4");
        Map<String, String> values = new LinkedHashMap<>();
        values.put(KEY, VALUE);
        context.recordPrefetch(values, 3L);
        context.skip(true);

        assertThatThrownBy(() -> template.opsForValue().get(KEY))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("redis down");
    }

    @Test
    @DisplayName("TC-P5 key 未在预取范围内：回源（不做跨 key 猜测）")
    void uncoveredKeyFallsBackToRealChannel() {
        RagRedisBatchContext context = RagRedisBatchContext.open("trace-p5");
        Map<String, String> values = new LinkedHashMap<>();
        values.put("kb:rag:slow:cfg:2", "{\"thresholdMs\":1000}");
        context.recordPrefetch(values, 3L);

        assertThatThrownBy(() -> template.opsForValue().get(KEY))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("redis down");
    }

    @Test
    @DisplayName("TC-P6 只拦截单 key get：写操作仍走真实通道")
    void writeOperationsAreNotIntercepted() {
        RagRedisBatchContext context = RagRedisBatchContext.open("trace-p6");
        Map<String, String> values = new LinkedHashMap<>();
        values.put(KEY, VALUE);
        context.recordPrefetch(values, 3L);

        assertThatThrownBy(() -> template.opsForValue().set(KEY, "another"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("redis down");
    }
}
