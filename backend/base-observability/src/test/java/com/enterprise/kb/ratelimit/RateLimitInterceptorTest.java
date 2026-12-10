package com.enterprise.kb.ratelimit;

import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.security.LoginUser;
import com.enterprise.kb.common.web.ApiResponseWriter;
import com.enterprise.kb.log.QueryLogStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.List;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 接口限流测试（TestContainers 起真实 Redis）。
 *
 * <p><b>为什么必须用真实 Redis</b>：限流的核心是一段 <b>Lua 脚本</b>——
 * 计数自增与过期时间设置的原子性、以及"首次计数才设过期"这个分支，
 * 只有真实 Redis 才会按真实语义执行。用替身测试等于在验证替身的行为，
 * 而这段脚本恰恰是最不能出错的地方（写错就是"用户被永久限流"）。</p>
 *
 * <p>覆盖两维度（用户 / IP）、路径隔离、窗口过期恢复、
 * 以及"Redis 故障时 fail-open"这条明确的可用性取舍。</p>
 *
 * @author 企业智能知识库项目组
 */
@Testcontainers
@org.junit.jupiter.api.Tag("integration")
class RateLimitInterceptorTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
            .withExposedPorts(6379);

    private static LettuceConnectionFactory connectionFactory;
    private static StringRedisTemplate redisTemplate;

    private static final ObjectMapper MAPPER = JsonMapper.builder().addModule(new JavaTimeModule()).build();

    private QueryLogStore queryLogStore;
    private RateLimitInterceptor interceptor;

    @BeforeAll
    static void initRedis() {
        connectionFactory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        connectionFactory.afterPropertiesSet();
        redisTemplate = new StringRedisTemplate(connectionFactory);
        redisTemplate.afterPropertiesSet();
    }

    @AfterAll
    static void closeRedis() {
        if (connectionFactory != null) {
            connectionFactory.destroy();
        }
    }

    @BeforeEach
    void setUp() {
        Objects.requireNonNull(redisTemplate.getConnectionFactory()).getConnection().serverCommands().flushAll();
        SecurityContextHolder.clearContext();

        queryLogStore = new QueryLogStore(redisTemplate, MAPPER);
        ReflectionTestUtils.setField(queryLogStore, "enabled", true);
        ReflectionTestUtils.setField(queryLogStore, "maxEntries", 100);
        ReflectionTestUtils.setField(queryLogStore, "ttlDays", 1L);

        interceptor = new RateLimitInterceptor(redisTemplate, new ApiResponseWriter(MAPPER), queryLogStore);
        ReflectionTestUtils.setField(interceptor, "enabled", true);
        ReflectionTestUtils.setField(interceptor, "windowSeconds", 60);
        ReflectionTestUtils.setField(interceptor, "userLimit", 3);
        ReflectionTestUtils.setField(interceptor, "ipLimit", 100);
        ReflectionTestUtils.setField(interceptor, "trustForwardedFor", false);

        login(1L, "admin");
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    // ==================================================================
    // 基本判定
    // ==================================================================

    @Test
    @DisplayName("阈值内的请求应全部放行")
    void shouldAllowRequestsWithinLimit() throws Exception {
        for (int i = 1; i <= 3; i++) {
            assertThat(interceptor.preHandle(request("/api/chat/ask", "10.0.0.1"),
                    new MockHttpServletResponse(), new Object())).as("第 %s 次应放行", i).isTrue();
        }
    }

    @Test
    @DisplayName("超过阈值应拒绝：429 + 统一错误码 10006 + Retry-After")
    void shouldRejectBeyondLimit() throws Exception {
        for (int i = 0; i < 3; i++) {
            interceptor.preHandle(request("/api/chat/ask", "10.0.0.1"), new MockHttpServletResponse(), new Object());
        }

        MockHttpServletResponse response = new MockHttpServletResponse();
        boolean allowed = interceptor.preHandle(request("/api/chat/ask", "10.0.0.1"), response, new Object());

        assertThat(allowed).isFalse();
        assertThat(response.getStatus())
                .as("限流必须对网关与监控可见，因此唯一一处不使用 HTTP 200 的接口")
                .isEqualTo(429);
        assertThat(response.getHeader("Retry-After")).isNotNull();
        assertThat(Integer.parseInt(Objects.requireNonNull(response.getHeader("Retry-After")))).isPositive();

        JsonNode body = MAPPER.readTree(response.getContentAsString());
        assertThat(body.path("code").asInt()).isEqualTo(ResultCode.RATE_LIMIT_EXCEEDED.getCode());
        assertThat(body.path("message").asText()).contains("请求过于频繁").contains("秒后重试");
        // 注意：traceId 由 TraceIdFilter 从 MDC 注入，本类是纯组件级测试（不经过过滤器链），
        // 因此这里不断言 traceId；它在 RateLimitApiTest 的接口级用例里验证
    }

    @Test
    @DisplayName("被限流的请求应记入查询日志，便于评估限流影响面")
    void rejectedRequestShouldBeLogged() throws Exception {
        for (int i = 0; i < 4; i++) {
            interceptor.preHandle(request("/api/chat/ask", "10.0.0.1"), new MockHttpServletResponse(), new Object());
        }

        List<QueryLogStore.QueryLogEntry> entries = queryLogStore.recent(10);
        assertThat(entries).hasSize(1);
        assertThat(entries.get(0).rateLimited()).isTrue();
        assertThat(entries.get(0).success()).isFalse();
        assertThat(entries.get(0).errorCode()).isEqualTo(String.valueOf(ResultCode.RATE_LIMIT_EXCEEDED.getCode()));
        assertThat(entries.get(0).source()).as("按路径推断来源，便于分来源统计").isEqualTo("chat");
    }

    // ==================================================================
    // 维度与隔离
    // ==================================================================

    @Test
    @DisplayName("不同用户各自计数，一个用户被打满不影响其他用户")
    void shouldIsolateUsers() throws Exception {
        for (int i = 0; i < 4; i++) {
            interceptor.preHandle(request("/api/chat/ask", "10.0.0.1"), new MockHttpServletResponse(), new Object());
        }

        login(2L, "viewer");
        assertThat(interceptor.preHandle(request("/api/chat/ask", "10.0.0.1"),
                new MockHttpServletResponse(), new Object()))
                .as("限流必须按用户隔离，否则一个用户能把全站用户挡住").isTrue();
    }

    @Test
    @DisplayName("不同接口各自计数，避免一个热点接口吃掉全部额度")
    void shouldIsolatePaths() throws Exception {
        for (int i = 0; i < 4; i++) {
            interceptor.preHandle(request("/api/chat/ask", "10.0.0.1"), new MockHttpServletResponse(), new Object());
        }

        assertThat(interceptor.preHandle(request("/api/agent/run", "10.0.0.1"),
                new MockHttpServletResponse(), new Object())).isTrue();
    }

    @Test
    @DisplayName("未登录请求按 IP 维度限流（挡住多账号绕过的第一层）")
    void shouldLimitAnonymousByIp() throws Exception {
        SecurityContextHolder.clearContext();
        ReflectionTestUtils.setField(interceptor, "ipLimit", 2);

        assertThat(interceptor.preHandle(request("/api/rag/query", "10.0.0.9"),
                new MockHttpServletResponse(), new Object())).isTrue();
        assertThat(interceptor.preHandle(request("/api/rag/query", "10.0.0.9"),
                new MockHttpServletResponse(), new Object())).isTrue();

        MockHttpServletResponse response = new MockHttpServletResponse();
        assertThat(interceptor.preHandle(request("/api/rag/query", "10.0.0.9"), response, new Object())).isFalse();
        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getContentAsString()).contains("IP");
    }

    @Test
    @DisplayName("默认不信任 X-Forwarded-For，避免客户端改头绕过 IP 限流")
    void shouldIgnoreForwardedForByDefault() throws Exception {
        SecurityContextHolder.clearContext();
        ReflectionTestUtils.setField(interceptor, "ipLimit", 1);

        MockHttpServletRequest first = request("/api/rag/query", "10.0.0.9");
        first.addHeader("X-Forwarded-For", "1.1.1.1");
        assertThat(interceptor.preHandle(first, new MockHttpServletResponse(), new Object())).isTrue();

        MockHttpServletRequest second = request("/api/rag/query", "10.0.0.9");
        second.addHeader("X-Forwarded-For", "2.2.2.2");
        assertThat(interceptor.preHandle(second, new MockHttpServletResponse(), new Object()))
                .as("换一个伪造的 XFF 不能重置计数").isFalse();
    }

    // ==================================================================
    // 窗口与降级
    // ==================================================================

    @Test
    @DisplayName("窗口过期后计数应重置（验证 Lua 里的 EXPIRE 分支真的生效）")
    void shouldResetAfterWindowExpires() throws Exception {
        ReflectionTestUtils.setField(interceptor, "windowSeconds", 1);
        ReflectionTestUtils.setField(interceptor, "userLimit", 1);

        assertThat(interceptor.preHandle(request("/api/chat/ask", "10.0.0.1"),
                new MockHttpServletResponse(), new Object())).isTrue();
        assertThat(interceptor.preHandle(request("/api/chat/ask", "10.0.0.1"),
                new MockHttpServletResponse(), new Object())).isFalse();

        Thread.sleep(1200L);

        assertThat(interceptor.preHandle(request("/api/chat/ask", "10.0.0.1"),
                new MockHttpServletResponse(), new Object()))
                .as("窗口过期后应恢复放行，否则就是永久限流").isTrue();
    }

    @Test
    @DisplayName("关闭限流时一律放行")
    void shouldAllowAllWhenDisabled() throws Exception {
        ReflectionTestUtils.setField(interceptor, "enabled", false);

        for (int i = 0; i < 10; i++) {
            assertThat(interceptor.preHandle(request("/api/chat/ask", "10.0.0.1"),
                    new MockHttpServletResponse(), new Object())).isTrue();
        }
    }

    @Test
    @DisplayName("Redis 不可用时应放行（fail-open）而不是让整个接口挂掉")
    void shouldFailOpenWhenRedisUnavailable() throws Exception {
        LettuceConnectionFactory brokenFactory = new LettuceConnectionFactory("127.0.0.1", 6399);
        brokenFactory.afterPropertiesSet();
        StringRedisTemplate broken = new StringRedisTemplate(brokenFactory);
        broken.afterPropertiesSet();
        try {
            RateLimitInterceptor brokenInterceptor = new RateLimitInterceptor(broken,
                    new ApiResponseWriter(MAPPER), queryLogStore);
            ReflectionTestUtils.setField(brokenInterceptor, "enabled", true);
            ReflectionTestUtils.setField(brokenInterceptor, "windowSeconds", 60);
            ReflectionTestUtils.setField(brokenInterceptor, "userLimit", 1);
            ReflectionTestUtils.setField(brokenInterceptor, "ipLimit", 1);
            ReflectionTestUtils.setField(brokenInterceptor, "trustForwardedFor", false);

            assertThat(brokenInterceptor.preHandle(request("/api/chat/ask", "10.0.0.1"),
                    new MockHttpServletResponse(), new Object()))
                    .as("限流组件故障不应升级为全站不可用").isTrue();
        } finally {
            brokenFactory.destroy();
        }
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    /**
     * 构造请求。
     *
     * @param path 路径
     * @param ip   客户端 IP
     * @return 请求
     */
    private MockHttpServletRequest request(String path, String ip) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", path);
        request.setRemoteAddr(ip);
        return request;
    }

    /**
     * 写入登录上下文。
     *
     * @param userId   用户ID
     * @param username 登录名
     */
    private void login(Long userId, String username) {
        LoginUser loginUser = new LoginUser(userId, username, null, "测试", 1,
                List.of("ROLE_ADMIN"), List.of("chat:ask"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(loginUser, null, loginUser.getAuthorities()));
    }
}
