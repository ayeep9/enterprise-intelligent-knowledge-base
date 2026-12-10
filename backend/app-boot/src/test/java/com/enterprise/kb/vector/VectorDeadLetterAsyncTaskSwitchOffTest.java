package com.enterprise.kb.vector;

import com.enterprise.kb.async.constant.AsyncTaskType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P2-29】灰度开关<b>关闭</b>时的兼容测试：老 Redis 进度链路必须完全不变。
 *
 * <p>断言：提交批量任务不产生 {@code kb_async_task} 记录、响应里没有 {@code asyncTaskId}、
 * 老的状态轮询接口（{@code /batch/status/{taskId}}）照旧可用。</p>
 *
 * @author 企业智能知识库项目组
 */
// 注意：这里**不覆盖配置**——应用默认就是 kb.vector.dl.use-async-task-center=false，
// 因此本用例直接验证"默认配置下的老链路"，同时复用默认 Spring 上下文，不额外增加测试上下文与连接压力。
@SpringBootTest
@AutoConfigureMockMvc
@DisplayName("P2-29：向量死信批量任务（开关关闭=老链路）")
@org.junit.jupiter.api.Tag("integration")
class VectorDeadLetterAsyncTaskSwitchOffTest {

    private static final long FIXTURE_KB_ID = 997_700_000_000_000_002L;

    private static final long DL_BASE = 997_700_000_000_300_000L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void prepare() {
        cleanUp();
        jdbcTemplate.update("INSERT INTO kb_knowledge_base (id, name, description, owner_id, visibility, doc_count, "
                        + "chunk_count, status, snapshot_enabled, create_time, update_time, create_by, deleted) "
                        + "VALUES (?, 'p229-off-kb', 'P2-29 off', 1, 0, 0, 0, 1, 1, NOW(), NOW(), 1, 0)",
                FIXTURE_KB_ID);
    }

    @AfterEach
    void cleanUp() {
        jdbcTemplate.update("DELETE FROM kb_async_task WHERE kb_id = ?", FIXTURE_KB_ID);
        jdbcTemplate.update("DELETE FROM kb_vector_delete_dl WHERE id BETWEEN ? AND ?", DL_BASE, DL_BASE + 999);
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id = ?", FIXTURE_KB_ID);
    }

    @Test
    @DisplayName("TC-O1：开关关闭 → 不生成任务中心记录，响应无 asyncTaskId，老状态接口照常可用")
    void shouldKeepLegacyPathWhenSwitchOff() throws Exception {
        String admin = login("admin", "123456");
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            long id = DL_BASE + i;
            jdbcTemplate.update("INSERT INTO kb_vector_delete_dl (id, doc_id, kb_id, chunk_ids, retry_count, "
                            + "max_retry, status, error_msg, create_time, update_time) "
                            + "VALUES (?, ?, ?, '[]', 0, 5, 0, 'P2-29 off fixture', NOW(), NOW())",
                    id, 997_700_000_000_400_000L + i, FIXTURE_KB_ID);
            ids.add(id);
        }

        JsonNode data = data(post("/api/vector/dead-letters/batch/archive")
                .header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"ids\":" + ids + "}"));

        // 老链路：仍是老消息与老 taskId，且没有 asyncTaskId
        assertThat(data.path("asyncTaskId").isMissingNode() || data.path("asyncTaskId").isNull()).isTrue();
        String legacyTaskId = data.path("taskId").asText();
        assertThat(legacyTaskId).hasSize(32);

        // 任务中心不应出现该库的任务记录
        Integer asyncCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM kb_async_task WHERE kb_id = ? AND task_type = ?",
                Integer.class, FIXTURE_KB_ID, AsyncTaskType.VECTOR_DL_BATCH);
        assertThat(asyncCount).as("开关关闭时不写任务中心记录").isZero();

        // 老状态轮询接口照常可用（等待任务收尾后再查）
        Thread.sleep(1200);
        JsonNode status = data(get("/api/vector/dead-letters/batch/status/" + legacyTaskId)
                .header("Authorization", "Bearer " + admin));
        assertThat(status.path("status").asText()).isEqualTo("COMPLETED");
        assertThat(status.path("total").asInt()).isEqualTo(2);
        assertThat(status.path("message").asText()).contains("归档");
    }

    /**
     * 发起请求并取 data 节点。
     *
     * @param builder 请求构造器
     * @return data 节点
     * @throws Exception 请求异常
     */
    private JsonNode data(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder builder)
            throws Exception {
        MvcResult result = mockMvc.perform(builder)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }

    /**
     * 登录并取令牌。
     *
     * @param username 用户名
     * @param password 密码
     * @return JWT
     * @throws Exception 请求异常
     */
    private String login(String username, String password) throws Exception {
        String body = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data").path("token").asText();
    }
}
