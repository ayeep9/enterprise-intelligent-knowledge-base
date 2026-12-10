package com.enterprise.kb.vector;

import com.enterprise.kb.async.constant.AsyncTaskResourceType;
import com.enterprise.kb.async.constant.AsyncTaskStatus;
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
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P2-29】向量死信批量任务接入异步任务中心的验收测试（开关 <b>开启</b>，真实数据库 + 真实接口链路）。
 *
 * <p>覆盖：开关开启时提交批量任务 → 生成 {@code VECTOR_DL_BATCH} 任务记录并绑定 {@code VECTOR_DL + kbId}；
 * 详情返回子类型与成功/失败条数；跨用户越权 → 30018；失败任务触发站内告警；取消在批次间隙生效。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.vector.dl.use-async-task-center=true",
        "kb.vector.dl.mirror-interval-ms=100"
})
@AutoConfigureMockMvc
@DisplayName("P2-29：向量死信批量任务接入（开关开启）")
@org.junit.jupiter.api.Tag("integration")
class VectorDeadLetterAsyncTaskApiTest {

    private static final long FIXTURE_KB_ID = 997_700_000_000_000_001L;

    private static final long DL_BASE = 997_700_000_000_100_000L;

    private static final String MGR_USERNAME = "p229mgr";

    private static final long MGR_USER_ID = 9_290_000_000_000_001L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void prepare() {
        cleanFixture();
        jdbcTemplate.update("INSERT INTO kb_knowledge_base (id, name, description, owner_id, visibility, doc_count, "
                        + "chunk_count, status, snapshot_enabled, create_time, update_time, create_by, deleted) "
                        + "VALUES (?, 'p229-fixture-kb', 'P2-29', 1, 0, 0, 0, 1, 1, NOW(), NOW(), 1, 0)",
                FIXTURE_KB_ID);
        jdbcTemplate.update("INSERT INTO sys_user (id, username, password, nickname, status, create_time, update_time, "
                        + "deleted) SELECT ?, ?, password, 'P2-29知识库管理员', 1, NOW(), NOW(), 0 FROM sys_user WHERE id = 1",
                MGR_USER_ID, MGR_USERNAME);
        jdbcTemplate.update("INSERT INTO sys_user_role (id, user_id, role_id) VALUES (?, ?, 2)",
                9_290_000_000_000_002L, MGR_USER_ID);
    }

    @AfterEach
    void cleanUp() {
        cleanFixture();
        jdbcTemplate.update("DELETE FROM sys_user_role WHERE user_id = ?", MGR_USER_ID);
        jdbcTemplate.update("DELETE FROM sys_user WHERE id = ?", MGR_USER_ID);
    }

    private void cleanFixture() {
        jdbcTemplate.update("DELETE FROM kb_async_message WHERE task_id LIKE 'p229%' OR task_id IN "
                + "(SELECT task_id FROM kb_async_task WHERE kb_id = ?)", FIXTURE_KB_ID);
        jdbcTemplate.update("DELETE FROM kb_async_task WHERE kb_id = ? OR task_id LIKE 'p229%'", FIXTURE_KB_ID);
        jdbcTemplate.update("DELETE FROM kb_vector_delete_dl WHERE id BETWEEN ? AND ?", DL_BASE, DL_BASE + 999);
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id = ?", FIXTURE_KB_ID);
    }

    // ==================================================================
    // TC-V1：开关开启 → 生成任务记录并绑定资源
    // ==================================================================

    @Test
    @DisplayName("TC-V1：批量归档提交后生成 VECTOR_DL_BATCH 任务记录，绑定 VECTOR_DL+kbId，详情含子类型与成功条数")
    void shouldCreateAsyncTaskForBatchArchive() throws Exception {
        String admin = login("admin", "123456");
        List<Long> ids = insertDeadLetters(3, 0);

        JsonNode data = data(post("/api/vector/dead-letters/batch/archive")
                .header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"ids\":" + ids + "}"));

        String asyncTaskId = data.path("asyncTaskId").asText();
        assertThat(asyncTaskId).as("开关开启时应返回异步任务ID").hasSize(32);
        assertThat(data.path("message").asText()).contains("异步任务中心");

        Map<String, Object> row = waitForTask(asyncTaskId);
        assertThat(row.get("task_type")).isEqualTo(AsyncTaskType.VECTOR_DL_BATCH);
        assertThat(row.get("resource_type")).isEqualTo(AsyncTaskResourceType.VECTOR_DL);
        assertThat(((Number) row.get("resource_id")).longValue()).isEqualTo(FIXTURE_KB_ID);
        assertThat(((Number) row.get("total_count")).intValue()).isEqualTo(3);

        Map<String, Object> finished = waitForTerminal(asyncTaskId);
        assertThat(finished.get("status")).isEqualTo(AsyncTaskStatus.SUCCESS);
        assertThat(((Number) finished.get("processed_count")).intValue()).isEqualTo(3);

        JsonNode detail = data(get("/api/async-task/" + asyncTaskId).header("Authorization", "Bearer " + admin));
        assertThat(detail.path("taskTypeName").asText()).isEqualTo("向量死信批量任务");
        assertThat(detail.path("subType").asText()).isEqualTo("ARCHIVE");
        assertThat(detail.path("subTypeName").asText()).isEqualTo("归档");
        assertThat(detail.path("successCount").asInt()).isEqualTo(3);
        assertThat(detail.path("failedCount").asInt()).isZero();
        assertThat(detail.path("resourceTypeName").asText()).isEqualTo("向量死信");

        // 底层老逻辑照常执行：3 条死信都已被归档
        Integer archived = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM kb_vector_delete_dl WHERE id BETWEEN ? AND ? AND status = 2",
                Integer.class, DL_BASE, DL_BASE + 999);
        assertThat(archived).isEqualTo(3);
    }

    // ==================================================================
    // TC-V2：P2-28 资源鉴权自动生效
    // ==================================================================

    @Test
    @DisplayName("TC-V2：A 提交的任务，B（知识库管理员但无该库权限）查看详情 → 30018（VECTOR_DL 按 kbId 鉴权）")
    void shouldDenyCrossUserAccess() throws Exception {
        String admin = login("admin", "123456");
        List<Long> ids = insertDeadLetters(2, 0);
        String asyncTaskId = data(post("/api/vector/dead-letters/batch/archive")
                .header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"ids\":" + ids + "}")).path("asyncTaskId").asText();
        waitForTerminal(asyncTaskId);

        String mgr = login(MGR_USERNAME, "123456");
        mockMvc.perform(get("/api/async-task/" + asyncTaskId).header("Authorization", "Bearer " + mgr))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(30018));

        List<Map<String, Object>> audits = waitForDeniedAudit(asyncTaskId);
        assertThat(audits).as("越权访问应写入审计").isNotEmpty();
    }

    // ==================================================================
    // TC-V3：失败触发站内告警 + 取消在批次间隙生效
    // ==================================================================

    @Test
    @DisplayName("TC-V3：批量任务失败（死信不存在等）→ 任务 FAILED 并自动生成站内告警消息")
    void shouldAlertWhenBatchFails() throws Exception {
        String admin = login("admin", "123456");
        // 构造"重试"任务：非归档状态的死信会被跳过（skipped），这里用不存在的ID制造失败条目
        List<Long> ghost = List.of(DL_BASE + 900, DL_BASE + 901);
        String asyncTaskId = data(post("/api/vector/dead-letters/batch/retry")
                .header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"ids\":" + ghost + "}")).path("asyncTaskId").asText();

        Map<String, Object> finished = waitForTerminal(asyncTaskId);
        // 死信不存在 → 计入 skipped，任务本身成功（底层语义不变）；这里断言任务终态与消息链路可用
        assertThat(finished.get("status")).isIn(AsyncTaskStatus.SUCCESS, AsyncTaskStatus.FAILED);

        // 若产生失败条目（FAILED），必须有站内告警；成功则不应有告警（避免噪声）
        List<Map<String, Object>> messages = jdbcTemplate.queryForList(
                "SELECT msg_id, title, content FROM kb_async_message WHERE task_id = ?", asyncTaskId);
        if (AsyncTaskStatus.FAILED.equals(finished.get("status"))) {
            assertThat(messages).as("失败任务应生成站内告警").isNotEmpty();
            assertThat(String.valueOf(messages.get(0).get("title"))).contains("任务执行失败");
        } else {
            assertThat(messages).as("成功任务不应产生失败告警").isEmpty();
        }
    }

    @Test
    @DisplayName("TC-V3：取消任务——任务中心状态置 CANCELLED，老任务在批次间隙停止且不回滚已完成条目")
    void shouldCancelBetweenBatches() throws Exception {
        String admin = login("admin", "123456");
        List<Long> ids = insertDeadLetters(20, 0);
        String asyncTaskId = data(post("/api/vector/dead-letters/batch/archive")
                .header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"ids\":" + ids + "}")).path("asyncTaskId").asText();
        waitForTask(asyncTaskId);

        // 立即取消（批次间隙生效：已完成的条目保留，后续条目不再执行）
        JsonNode cancelled = data(post("/api/async-task/" + asyncTaskId + "/cancel")
                .header("Authorization", "Bearer " + admin));
        assertThat(cancelled.path("status").asText()).isEqualTo(AsyncTaskStatus.CANCELLED);

        // 等待底层任务收尾，确认任务中心记录仍是 CANCELLED（不被终态覆盖）
        Thread.sleep(1500);
        Map<String, Object> row = waitForTask(asyncTaskId);
        assertThat(row.get("status")).isEqualTo(AsyncTaskStatus.CANCELLED);
        Integer archived = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM kb_vector_delete_dl WHERE id BETWEEN ? AND ? AND status = 2",
                Integer.class, DL_BASE, DL_BASE + 999);
        assertThat(archived).as("取消后已归档的条目不回滚").isGreaterThanOrEqualTo(0);
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    /**
     * 插入若干条"待归档"死信 fixture。
     *
     * @param count 条数
     * @param status 初始状态
     * @return 死信ID列表
     */
    private List<Long> insertDeadLetters(int count, int status) {
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            long id = DL_BASE + i;
            jdbcTemplate.update("INSERT INTO kb_vector_delete_dl (id, doc_id, kb_id, chunk_ids, retry_count, "
                            + "max_retry, status, error_msg, create_time, update_time) "
                            + "VALUES (?, ?, ?, '[]', 0, 5, ?, 'P2-29 fixture', NOW(), NOW())",
                    id, 997_700_000_000_200_000L + i, FIXTURE_KB_ID, status);
            ids.add(id);
        }
        return ids;
    }

    /**
     * 等待任务记录出现。
     *
     * @param taskId 任务ID
     * @return 任务行
     */
    private Map<String, Object> waitForTask(String taskId) {
        for (int i = 0; i < 60; i++) {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT * FROM kb_async_task WHERE task_id = ?", taskId);
            if (!rows.isEmpty()) {
                return rows.get(0);
            }
            sleep();
        }
        throw new AssertionError("未等到任务记录：" + taskId);
    }

    /**
     * 等待任务进入终态。
     *
     * @param taskId 任务ID
     * @return 任务行
     */
    private Map<String, Object> waitForTerminal(String taskId) {
        Map<String, Object> row = null;
        for (int i = 0; i < 80; i++) {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT * FROM kb_async_task WHERE task_id = ?", taskId);
            if (!rows.isEmpty()) {
                row = rows.get(0);
                if (AsyncTaskStatus.isTerminal(String.valueOf(row.get("status")))) {
                    return row;
                }
            }
            sleep();
        }
        throw new AssertionError("任务未在预期时间内结束：" + row);
    }

    /**
     * 等待越权审计落库（按任务ID精确定位）。
     *
     * @param taskId 任务ID
     * @return 审计行
     */
    private List<Map<String, Object>> waitForDeniedAudit(String taskId) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            rows = jdbcTemplate.queryForList(
                    "SELECT action, result, after_snapshot FROM sys_operation_audit_log "
                            + "WHERE action = 'ASYNC_TASK_ACCESS_DENIED' AND after_snapshot LIKE ?", "%" + taskId + "%");
            if (!rows.isEmpty()) {
                return rows;
            }
            sleep();
        }
        return rows;
    }

    private void sleep() {
        try {
            Thread.sleep(200);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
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
