package com.enterprise.kb.async;

import com.enterprise.kb.async.constant.AsyncTaskStatus;
import com.enterprise.kb.async.constant.AsyncTaskType;
import com.enterprise.kb.async.service.AsyncTaskService;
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
 * 【P2-26】异步任务中心接口验收测试（真实数据库）。
 *
 * <p>覆盖：列表多条件筛选、详情（含失败明细与可取消标记）、取消（含幂等与终态拒绝）、
 * 权限拦截、查看/取消审计，以及<b>过期任务自动清理</b>。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest
@AutoConfigureMockMvc
@DisplayName("P2-26：异步任务中心接口")
@org.junit.jupiter.api.Tag("integration")
class AsyncTaskApiTest {

    /** fixture 任务ID前缀（便于精确清理） */
    private static final String TASK_PREFIX = "p226fixture";

    private static final String RUNNING_TASK = TASK_PREFIX + "0000000000000000001";

    private static final String FAILED_TASK = TASK_PREFIX + "0000000000000000002";

    private static final String SUCCESS_TASK = TASK_PREFIX + "0000000000000000003";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private AsyncTaskService asyncTaskService;

    @BeforeEach
    void prepareFixture() {
        cleanFixture();
        insertTask(RUNNING_TASK, AsyncTaskType.DOC_BATCH_RESTORE, AsyncTaskStatus.RUNNING, 10, 4, 0, null);
        insertTask(FAILED_TASK, AsyncTaskType.DOC_BATCH_PURGE, AsyncTaskStatus.FAILED, 3, 3, 2,
                "DuplicateKeyException: MD5 冲突 @ com.enterprise.kb.document.service.DocRecycleService.restoreInternal");
        insertTask(SUCCESS_TASK, AsyncTaskType.DOC_BATCH_RESTORE, AsyncTaskStatus.SUCCESS, 2, 2, 0, "全部成功");
    }

    @AfterEach
    void cleanFixture() {
        jdbcTemplate.update("DELETE FROM kb_async_task WHERE task_id LIKE ?", TASK_PREFIX + "%");
    }

    // ==================================================================
    // TC-T1：列表筛选
    // ==================================================================

    @Test
    @DisplayName("TC-T1：列表支持按类型/状态/创建人筛选，并返回类型展示名与进度字段")
    void shouldListWithFilters() throws Exception {
        String admin = login("admin", "123456");

        JsonNode byType = data(get("/api/async-task/list")
                .header("Authorization", "Bearer " + admin)
                .param("taskType", AsyncTaskType.DOC_BATCH_PURGE)
                .param("size", "50"));
        assertThat(byType.path("total").asInt()).isGreaterThanOrEqualTo(1);
        List<String> types = new ArrayList<>();
        for (JsonNode record : byType.path("records")) {
            types.add(record.path("taskType").asText());
        }
        assertThat(types).contains(AsyncTaskType.DOC_BATCH_PURGE).doesNotContain(AsyncTaskType.DOC_BATCH_RESTORE);

        JsonNode byStatus = data(get("/api/async-task/list")
                .header("Authorization", "Bearer " + admin)
                .param("status", AsyncTaskStatus.RUNNING)
                .param("size", "50"));
        assertThat(byStatus.path("total").asInt()).isGreaterThanOrEqualTo(1);
        for (JsonNode record : byStatus.path("records")) {
            assertThat(record.path("status").asText()).isEqualTo(AsyncTaskStatus.RUNNING);
        }

        JsonNode byCreator = data(get("/api/async-task/list")
                .header("Authorization", "Bearer " + admin)
                .param("createBy", "fixture-creator")
                .param("size", "50"));
        assertThat(byCreator.path("total").asInt()).isEqualTo(3);
        assertThat(byCreator.path("records").get(0).path("createBy").asText()).isEqualTo("fixture-creator");
        assertThat(byCreator.path("records").get(0).path("taskTypeName").asText()).isNotBlank();
        assertThat(byCreator.path("records").get(0).has("progressPercent")).isTrue();

        // 时间范围：未来区间应为空
        JsonNode future = data(get("/api/async-task/list")
                .header("Authorization", "Bearer " + admin)
                .param("createBy", "fixture-creator")
                .param("startTime", LocalDateTime.now().plusDays(1).toString()));
        assertThat(future.path("total").asInt()).isZero();
    }

    @Test
    @DisplayName("TC-T1：非法类型/状态参数被拒绝（10001）")
    void shouldRejectInvalidFilters() throws Exception {
        String admin = login("admin", "123456");
        mockMvc.perform(get("/api/async-task/list")
                        .header("Authorization", "Bearer " + admin)
                        .param("taskType", "NOT_A_TYPE"))
                .andExpect(jsonPath("$.code").value(10001));
    }

    // ==================================================================
    // TC-T2：详情
    // ==================================================================

    @Test
    @DisplayName("TC-T2：详情返回进度、关联文档列表、失败明细与可取消标记（并写查看审计）")
    void shouldReturnDetail() throws Exception {
        String admin = login("admin", "123456");

        JsonNode detail = data(get("/api/async-task/" + FAILED_TASK)
                .header("Authorization", "Bearer " + admin));

        assertThat(detail.path("taskId").asText()).isEqualTo(FAILED_TASK);
        assertThat(detail.path("status").asText()).isEqualTo(AsyncTaskStatus.FAILED);
        assertThat(detail.path("totalCount").asInt()).isEqualTo(3);
        assertThat(detail.path("failedCount").asInt()).isEqualTo(2);
        assertThat(detail.path("progressPercent").asInt()).isEqualTo(100);
        assertThat(detail.path("errorSummary").asText()).contains("MD5 冲突");
        assertThat(detail.path("cancellable").asBoolean()).isFalse();
        assertThat(detail.path("docIds")).hasSize(2);
        assertThat(detail.path("expireTime").asText()).isNotBlank();

        // 运行中任务可取消
        JsonNode running = data(get("/api/async-task/" + RUNNING_TASK)
                .header("Authorization", "Bearer " + admin));
        assertThat(running.path("cancellable").asBoolean()).isTrue();

        // 审计表是全局的、只增不删：这里断言"至少有本次两条、且能定位到本 fixture 任务"，
        // 而不是断言精确条数（历史运行会累积记录）。
        assertThat(waitForAuditOfTask("ASYNC_TASK_VIEW", RUNNING_TASK)).isNotEmpty();
        assertThat(waitForAuditOfTask("ASYNC_TASK_VIEW", FAILED_TASK)).isNotEmpty();
    }

    @Test
    @DisplayName("TC-T2：任务不存在 → 30016")
    void shouldReportTaskNotFound() throws Exception {
        String admin = login("admin", "123456");
        mockMvc.perform(get("/api/async-task/" + TASK_PREFIX + "notexist")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(30016));
    }

    // ==================================================================
    // TC-T3：取消
    // ==================================================================

    @Test
    @DisplayName("TC-T3：取消运行中任务 → CANCELLED 且写审计；重复取消幂等；已结束任务拒绝取消")
    void shouldCancelTask() throws Exception {
        String admin = login("admin", "123456");

        JsonNode cancelled = data(post("/api/async-task/" + RUNNING_TASK + "/cancel")
                .header("Authorization", "Bearer " + admin));
        assertThat(cancelled.path("status").asText()).isEqualTo(AsyncTaskStatus.CANCELLED);
        assertThat(cancelled.path("endTime").asText()).isNotBlank();
        assertThat(cancelled.path("cancellable").asBoolean()).isFalse();

        // 幂等：再次取消仍是 200 + CANCELLED
        JsonNode again = data(post("/api/async-task/" + RUNNING_TASK + "/cancel")
                .header("Authorization", "Bearer " + admin));
        assertThat(again.path("status").asText()).isEqualTo(AsyncTaskStatus.CANCELLED);

        // 已完成任务拒绝取消
        mockMvc.perform(post("/api/async-task/" + SUCCESS_TASK + "/cancel")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001));

        // 两次取消各写一条审计；按任务精确定位，避免读到其他用例的审计
        assertThat(waitForAuditOfTask("ASYNC_TASK_CANCEL", RUNNING_TASK)).hasSizeGreaterThanOrEqualTo(2);
    }

    // ==================================================================
    // TC-T4：权限
    // ==================================================================

    @Test
    @DisplayName("TC-T4：无 async:task:list/cancel 权限（只读账号）→ 20002")
    void shouldRespectPermissions() throws Exception {
        String viewer = login("viewer", "123456");

        mockMvc.perform(get("/api/async-task/list").header("Authorization", "Bearer " + viewer))
                .andExpect(jsonPath("$.code").value(20002));
        mockMvc.perform(get("/api/async-task/" + RUNNING_TASK).header("Authorization", "Bearer " + viewer))
                .andExpect(jsonPath("$.code").value(20002));
        mockMvc.perform(post("/api/async-task/" + RUNNING_TASK + "/cancel")
                        .header("Authorization", "Bearer " + viewer))
                .andExpect(jsonPath("$.code").value(20002));
    }

    // ==================================================================
    // TC-T5：过期清理
    // ==================================================================

    @Test
    @DisplayName("TC-T5：过期任务（创建时间早于保留天数）被自动清理，未过期的保留")
    void shouldCleanExpiredTasks() {
        jdbcTemplate.update("INSERT INTO kb_async_task (task_id, task_type, status, total_count, processed_count, "
                        + "failed_count, progress_percent, create_by, create_time, expire_time) "
                        + "VALUES (?, ?, ?, 1, 1, 0, 100, 'fixture-creator', ?, ?)",
                TASK_PREFIX + "expired", AsyncTaskType.DOC_BATCH_RESTORE, AsyncTaskStatus.SUCCESS,
                LocalDateTime.now().minusDays(60), LocalDateTime.now().minusDays(30));

        int deleted = asyncTaskService.cleanExpired();

        assertThat(deleted).isGreaterThanOrEqualTo(1);
        Integer expiredLeft = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM kb_async_task WHERE task_id = ?", Integer.class, TASK_PREFIX + "expired");
        Integer freshLeft = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM kb_async_task WHERE task_id = ?", Integer.class, RUNNING_TASK);
        assertThat(expiredLeft).isZero();
        assertThat(freshLeft).as("未过期任务必须保留").isEqualTo(1);
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    /**
     * 轮询等待审计落库（异步写出）。
     *
     * @param action   动作
     * @param atLeast  期望至少多少条
     * @return 审计行
     */
    /**
     * 按任务ID精确轮询审计（避免读到同批次其他用例的审计：审计表全局共享）
     *
     * @param action 动作
     * @param taskId 任务ID
     * @return 审计行
     */
    private List<Map<String, Object>> waitForAuditOfTask(String action, String taskId) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            rows = jdbcTemplate.queryForList(
                    "SELECT action, module, result, after_snapshot FROM sys_operation_audit_log "
                            + "WHERE action = ? AND after_snapshot LIKE ? ORDER BY id DESC", action,
                    "%" + taskId + "%");
            if (!rows.isEmpty()) {
                return rows;
            }
            sleepQuietly();
        }
        return rows;
    }

    /** 短暂等待（审计异步写入） */
    private void sleepQuietly() {
        try {
            Thread.sleep(200);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private List<Map<String, Object>> waitForAudit(String action, int atLeast) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            rows = jdbcTemplate.queryForList(
                    "SELECT action, module, result, after_snapshot FROM sys_operation_audit_log "
                            + "WHERE action = ? ORDER BY id DESC LIMIT 5", action);
            if (rows.size() >= atLeast) {
                return rows;
            }
            try {
                Thread.sleep(150);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return rows;
    }

    /**
     * 插入任务 fixture。
     *
     * @param taskId    任务ID
     * @param type      类型
     * @param status    状态
     * @param total     总数
     * @param processed 已完成
     * @param failed    失败数
     * @param error     异常摘要（可空）
     */
    private void insertTask(String taskId, String type, String status, int total, int processed,
                            int failed, String error) {
        jdbcTemplate.update("INSERT INTO kb_async_task (task_id, task_type, kb_id, doc_ids, status, total_count, "
                        + "processed_count, failed_count, progress_percent, error_summary, create_by, create_time, "
                        + "end_time, expire_time) VALUES (?, ?, 1, ?, ?, ?, ?, ?, ?, ?, 'fixture-creator', ?, ?, ?)",
                taskId, type, "[998200000000000001,998200000000000002]", status, total, processed, failed,
                total == 0 ? 100 : (int) Math.round(processed * 100.0 / total), error,
                LocalDateTime.now().minusMinutes(5),
                AsyncTaskStatus.isTerminal(status) ? LocalDateTime.now().minusMinutes(4) : null,
                LocalDateTime.now().plusDays(30));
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
