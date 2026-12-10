package com.enterprise.kb.ratelimit;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P2-17】自定义限流路径的接口级验收测试（问题 B）。
 *
 * <p>单元测试（{@link RateLimitPathPatternConfigTest}）证明"YAML 数组能被绑定"；
 * 这里证明"绑定结果真的挂到了 MVC 链路上"：自定义路径被限流、
 * 未列入自定义配置的默认路径不再被限流（覆盖而非合并）。</p>
 *
 * <p>本类把阈值压到 1 次/窗口，并在每个用例前清掉 {@code kb:rl:*} 计数键，
 * 保证"第 1 次放行、第 2 次 429"的判定与执行次数无关、可重复执行。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.ratelimit.enabled=true",
        "kb.ratelimit.window-seconds=60",
        "kb.ratelimit.user-limit=1",
        "kb.ratelimit.ip-limit=100",
        "kb.ratelimit.path-patterns[0]=/api/documents/**"
})
@AutoConfigureMockMvc
@DisplayName("P2-17：自定义限流路径生效")
@org.junit.jupiter.api.Tag("integration")
class RateLimitPathPatternApiTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private RateLimitConfig rateLimitConfig;

    @BeforeEach
    void clearCounters() {
        Set<String> keys = redisTemplate.keys("kb:rl:*");
        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
    }

    @Test
    @DisplayName("TC-B5：生效路径集合来自外部配置（不再使用内置默认集合）")
    void effectivePatternsShouldComeFromConfiguration() {
        assertThat(rateLimitConfig.resolvePathPatterns())
                .as("kb.ratelimit.path-patterns 配置后应完全接管")
                .containsExactly("/api/documents/**");
    }

    @Test
    @DisplayName("TC-B6：自定义路径 /api/documents/** 被限流（第 2 次 429 + 10006）")
    void customPatternShouldBeLimited() throws Exception {
        String token = login();

        mockMvc.perform(get("/api/documents?pageNum=1&pageSize=1").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());

        String body = mockMvc.perform(get("/api/documents?pageNum=1&pageSize=1")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(objectMapper.readTree(body).path("code").asInt()).isEqualTo(10006);
    }

    @Test
    @DisplayName("TC-B7：未列入自定义配置的默认路径不再被限流（覆盖而非合并）")
    void defaultOnlyPatternShouldNotBeLimitedAnymore() throws Exception {
        String token = login();

        // /api/audit/log/export 属于内置默认集合，但不在本类的自定义配置里；
        // 阈值已被压到 1 次/窗口，若仍被限流第 2 次就会是 429。
        for (int i = 0; i < 3; i++) {
            mockMvc.perform(get("/api/audit/log/export?module=RECYCLE").header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk());
        }
        assertThat(rateLimitConfig.resolvePathPatterns()).doesNotContain("/api/audit/log/export");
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
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data").path("token").asText();
    }
}
