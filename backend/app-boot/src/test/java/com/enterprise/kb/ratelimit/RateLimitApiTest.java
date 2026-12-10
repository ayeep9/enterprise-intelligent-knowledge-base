package com.enterprise.kb.ratelimit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 限流接口级集成测试。
 *
 * <p>单元测试（{@link RateLimitInterceptorTest}）验证的是限流算法本身；
 * 这里验证的是<b>它真的挂在了 HTTP 链路上</b>——拦截器注册、
 * 路径范围配置、以及"状态轮询类 GET 不被限流"这条防误伤的约定。
 * 这两类问题只有走完整 MVC 栈才能发现。</p>
 *
 * <p>为了让限流真正触发，本类把阈值压到 2 次/窗口。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.minio.bucket=kb-documents-test",
        "kb.milvus.collection-name=kb_chunk_test",
        "kb.agent.mode=local",
        "kb.ratelimit.enabled=true",
        "kb.ratelimit.window-seconds=60",
        "kb.ratelimit.user-limit=2",
        "kb.ratelimit.ip-limit=100"
})
@AutoConfigureMockMvc
@org.junit.jupiter.api.Tag("integration")
class RateLimitApiTest {

    /**
     * Redis 容器（静态初始化显式启动，避免与 Spring 上下文创建的顺序竞争，
     * 原因见 {@code ChatApiTest} 中的同类说明）。
     */
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
            .withExposedPorts(6379);

    static {
        REDIS.start();
    }

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    @DisplayName("超过阈值应返回 429 + 10006，且 Retry-After 与提示语可用于前端退避")
    void shouldRejectWhenExceedingLimit() throws Exception {
        String token = login();

        // 限流按「用户 + 路径」计数，因此这里对同一个路径连发 3 次
        mockMvc.perform(post("/api/chat/sessions")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"限流测试\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/chat/sessions")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"限流测试\"}"))
                .andExpect(status().isOk());

        String body = mockMvc.perform(post("/api/chat/sessions")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"限流测试\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .header().exists("Retry-After"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        JsonNode json = objectMapper.readTree(body);
        assertThat(json.path("code").asInt()).isEqualTo(10006);
        assertThat(json.path("message").asText()).contains("请求过于频繁");
        assertThat(json.path("traceId").asText()).as("限流响应也要带 traceId，便于定位").isNotBlank();
    }

    @Test
    @DisplayName("状态轮询类 GET 不在限流范围，避免前端轮询把自己限流")
    void statusPollingShouldNotBeLimited() throws Exception {
        for (int i = 0; i < 6; i++) {
            mockMvc.perform(get("/api/documents?pageNum=1&pageSize=1").header("Authorization", "Bearer " + login()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0));
        }
    }

    /**
     * 登录并取令牌。
     *
     * @return JWT
     * @throws Exception 请求失败
     */
    private String login() throws Exception {
        String body = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"123456\"}"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data").path("token").asText();
    }
}
