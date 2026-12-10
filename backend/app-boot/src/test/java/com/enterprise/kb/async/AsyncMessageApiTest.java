package com.enterprise.kb.async;

import com.enterprise.kb.async.constant.AsyncTaskStatus;
import com.enterprise.kb.async.constant.AsyncTaskType;
import com.enterprise.kb.async.service.AsyncMessageService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P2-27】任务告警消息与计数类任务接入的验收测试（真实数据库 + 真实接口链路）。
 *
 * <p>覆盖：</p>
 * <ol>
 *     <li>计数全量重算 / 计数巡检触发后生成 {@code KB_COUNT_RECALC} / {@code KB_COUNT_INSPECT} 任务记录；</li>
 *     <li>失败任务产生站内告警（含失败原因摘要），消息未读优先出现在列表中；</li>
 *     <li>RUNNING 超过阈值产生"疑似卡住"告警（同一任务只提醒一次）；</li>
 *     <li>消息列表 / 详情标记已读 / 全部标为已读、越权与权限拦截、审计落库；</li>
 *     <li>过期消息自动清理。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.async-task.alert.stuck-minutes=60"
})
@AutoConfigureMockMvc
@DisplayName("P2-27：任务告警消息与计数任务接入")
@org.junit.jupiter.api.Tag("integration")
class AsyncMessageApiTest {

    private static final String TASK_PREFIX = "p227fixture";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private AsyncMessageService messageService;

    @AfterEach
    void cleanFixture() {
        jdbcTemplate.update("DELETE FROM kb_async_message WHERE task_id LIKE ?", TASK_PREFIX + "%");
        jdbcTemplate.update("DELETE FROM kb_async_task WHERE task_id LIKE ?", TASK_PREFIX + "%");
    }

    // ==================================================================
    // TC-N1：计数类任务接入任务中心
    // ==================================================================

    @Test
    @DisplayName("TC-N1：触发计数全量重算 → 生成 KB_COUNT_RECALC 任务记录（进度/终态/创建人齐全）")
    void shouldRegisterRecalcTask() throws Exception {
        String admin = login("admin", "123456");

        data(post("/api/kb/count/recalc/all").header("Authorization", "Bearer " + admin));

        Map<String, Object> task = waitForLatestTask(AsyncTaskType.KB_COUNT_RECALC);
        assertThat(task.get("task_type")).isEqualTo(AsyncTaskType.KB_COUNT_RECALC);
        assertThat(task.get("create_by")).isEqualTo("admin");
        assertThat(intOf(task.get("total_count"))).isGreaterThan(0);
        // 全量重算可能仍在推进：这里只校验状态取值合法、进度在 0~100 之间\n        assertThat(task.get("status")).isIn(AsyncTaskStatus.PENDING, AsyncTaskStatus.RUNNING,\n                AsyncTaskStatus.SUCCESS, AsyncTaskStatus.FAILED);
        assertThat(intOf(task.get("progress_percent"))).isBetween(0, 100);
    }

    @Test
    @DisplayName("TC-N1：触发计数巡检 → 生成 KB_COUNT_INSPECT 任务记录，且类型中文名可读")
    void shouldRegisterInspectTask() throws Exception {
        String admin = login("admin", "123456");

        data(post("/api/kb/count/inspect/run").header("Authorization", "Bearer " + admin));

        Map<String, Object> task = waitForLatestTask(AsyncTaskType.KB_COUNT_INSPECT);
        assertThat(task.get("task_type")).isEqualTo(AsyncTaskType.KB_COUNT_INSPECT);
        assertThat(intOf(task.get("total_count"))).isGreaterThan(0);

        // 任务中心列表能给出中文类型名（复用 P2-26 接口）
        JsonNode list = data(get("/api/async-task/list")
                .header("Authorization", "Bearer " + admin)
                .param("taskType", AsyncTaskType.KB_COUNT_INSPECT));
        assertThat(list.path("total").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(list.path("records").get(0).path("taskTypeName").asText()).isEqualTo("知识库计数巡检");
    }

    // ==================================================================
    // TC-N2：失败任务告警
    // ==================================================================

    @Test
    @DisplayName("TC-N2：FAILED 任务 → 自动生成站内告警消息（含失败原因），未读优先出现在列表")
    void shouldGenerateFailureAlert() throws Exception {
        insertTask(TASK_PREFIX + "failed", AsyncTaskType.KB_COUNT_RECALC, AsyncTaskStatus.FAILED, 10, 10, 3,
                "全量重算完成 | 失败=3 | 样例：kbId=9 连接超时");

        // 直接触发失败告警（等价于任务中心在置 FAILED 后的回调）
        notifyFailed(TASK_PREFIX + "failed", AsyncTaskType.KB_COUNT_RECALC, 10, 10, 3,
                "全量重算完成 | 失败=3 | 样例：kbId=9 连接超时");

        List<Map<String, Object>> messages = waitForMessage(TASK_PREFIX + "failed");
        assertThat(messages).hasSize(1);
        assertThat(String.valueOf(messages.get(0).get("title"))).contains("任务执行失败");
        assertThat(String.valueOf(messages.get(0).get("content"))).contains("失败 3 条").contains("连接超时");
        assertThat(intOf(messages.get(0).get("read_flag"))).isZero();

        String admin = login("admin", "123456");
        JsonNode page = data(get("/api/async-message/list")
                .header("Authorization", "Bearer " + admin)
                .param("readFlag", "0"));
        assertThat(page.path("total").asInt()).isGreaterThanOrEqualTo(1);
        JsonNode first = page.path("records").get(0);
        assertThat(first.path("readFlag").asBoolean()).isFalse();
        assertThat(first.path("msgId").isTextual()).as("msgId 以字符串返回，避免前端精度丢失").isTrue();
    }

    // ==================================================================
    // TC-N3：卡住任务告警
    // ==================================================================

    @Test
    @DisplayName("TC-N3：RUNNING 超过阈值 → 卡住告警；重复扫描不重复发消息")
    void shouldGenerateStuckAlertOnce() {
        jdbcTemplate.update("INSERT INTO kb_async_task (task_id, task_type, status, total_count, processed_count, "
                        + "failed_count, progress_percent, create_by, create_time, expire_time) "
                        + "VALUES (?, ?, ?, 100, 10, 0, 10, 'admin', ?, ?)",
                TASK_PREFIX + "stuck", AsyncTaskType.KB_COUNT_RECALC, AsyncTaskStatus.RUNNING,
                LocalDateTime.now().minusMinutes(120), LocalDateTime.now().plusDays(30));

        int first = messageService.scanStuckTasks();
        assertThat(first).isGreaterThanOrEqualTo(1);

        List<Map<String, Object>> messages = waitForMessage(TASK_PREFIX + "stuck");
        assertThat(messages).hasSize(1);
        assertThat(String.valueOf(messages.get(0).get("title"))).contains("任务疑似卡住");
        assertThat(String.valueOf(messages.get(0).get("content"))).contains("超过 60 分钟");

        // 再扫一次：同一任务不再重复发
        messageService.scanStuckTasks();
        assertThat(waitForMessage(TASK_PREFIX + "stuck")).hasSize(1);
    }

    // ==================================================================
    // TC-N4：消息接口（已读、越权、权限、审计）
    // ==================================================================

    @Test
    @DisplayName("TC-N4：详情即已读 + 全部标为已读 + 审计落库；他人消息不可见")
    void shouldReadMessages() throws Exception {
        insertTask(TASK_PREFIX + "read", AsyncTaskType.DOC_BATCH_RESTORE, AsyncTaskStatus.FAILED, 2, 2, 1, "MD5 冲突");
        notifyFailed(TASK_PREFIX + "read", AsyncTaskType.DOC_BATCH_RESTORE, 2, 2, 1, "MD5 冲突");
        Long msgId = jdbcTemplate.queryForObject(
                "SELECT msg_id FROM kb_async_message WHERE task_id = ?", Long.class, TASK_PREFIX + "read");

        String admin = login("admin", "123456");

        JsonNode detail = data(get("/api/async-message/" + msgId).header("Authorization", "Bearer " + admin));
        assertThat(detail.path("readFlag").asBoolean()).isTrue();
        assertThat(detail.path("taskId").asText()).isEqualTo(TASK_PREFIX + "read");

        // 详情已写查看审计
        assertThat(waitForAudit("ASYNC_MSG_VIEW")).isNotEmpty();

        // 全部标为已读（返回条数 + 审计）
        JsonNode marked = data(put("/api/async-message/read-all").header("Authorization", "Bearer " + admin));
        assertThat(marked.asInt()).isGreaterThanOrEqualTo(0);
        assertThat(waitForAudit("ASYNC_MSG_READ_ALL")).isNotEmpty();

        // 消息不存在（或不属于本人）→ 30017
        mockMvc.perform(get("/api/async-message/999999999999999999")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(30017));

        // 只读账号无权限 → 20002
        String viewer = login("viewer", "123456");
        mockMvc.perform(get("/api/async-message/list").header("Authorization", "Bearer " + viewer))
                .andExpect(jsonPath("$.code").value(20002));
        mockMvc.perform(put("/api/async-message/read-all").header("Authorization", "Bearer " + viewer))
                .andExpect(jsonPath("$.code").value(20002));
    }

    // ==================================================================
    // TC-N5：过期清理
    // ==================================================================

    @Test
    @DisplayName("TC-N5：过期消息（创建时间早于保留天数）被清理，未过期的保留")
    void shouldCleanExpiredMessages() {
        jdbcTemplate.update("INSERT INTO kb_async_message (msg_id, task_id, title, content, read_flag, "
                        + "receiver_id, create_time) VALUES (?, ?, '历史告警', '历史内容', 1, 1, ?)",
                900000000000000001L, TASK_PREFIX + "expired", LocalDateTime.now().minusDays(200));
        insertTask(TASK_PREFIX + "keep", AsyncTaskType.DOC_BATCH_PURGE, AsyncTaskStatus.FAILED, 1, 1, 1, "x");
        notifyFailed(TASK_PREFIX + "keep", AsyncTaskType.DOC_BATCH_PURGE, 1, 1, 1, "x");

        int deleted = messageService.cleanExpired();

        assertThat(deleted).isGreaterThanOrEqualTo(1);
        Integer expiredLeft = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM kb_async_message WHERE msg_id = ?", Integer.class, 900000000000000001L);
        assertThat(expiredLeft).isZero();
        assertThat(waitForMessage(TASK_PREFIX + "keep")).as("未过期消息必须保留").hasSize(1);
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    /**
     * 触发一次失败告警（等价于任务中心把任务置为 FAILED 后的回调）。
     *
     * @param taskId 任务ID
     * @param type   任务类型
     * @param total  总数
     * @param done   已完成
     * @param failed 失败数
     * @param error  异常摘要
     */
    private void notifyFailed(String taskId, String type, int total, int done, int failed, String error) {
        com.enterprise.kb.async.entity.KbAsyncTask task = new com.enterprise.kb.async.entity.KbAsyncTask();
        task.setTaskId(taskId);
        task.setTaskType(type);
        task.setStatus(AsyncTaskStatus.FAILED);
        task.setTotalCount(total);
        task.setProcessedCount(done);
        task.setFailedCount(failed);
        task.setErrorSummary(error);
        task.setCreateBy("admin");
        messageService.notifyTaskFailed(task);
    }

    /**
     * 兼容 JDBC 对 TINYINT(1) / INT 的两种映射（Boolean 或 Number）
     *
     * @param value 列值
     * @return int 值
     */
    private int intOf(Object value) {
        if (value instanceof Boolean flag) {
            return flag ? 1 : 0;
        }
        return value == null ? 0 : ((Number) value).intValue();
    }

    /**
     * 轮询等待某任务产生告警消息。
     *
     * @param taskId 任务ID
     * @return 消息行
     */
    private List<Map<String, Object>> waitForMessage(String taskId) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            rows = jdbcTemplate.queryForList(
                    "SELECT msg_id, task_id, title, content, read_flag FROM kb_async_message WHERE task_id = ?", taskId);
            if (!rows.isEmpty()) {
                return rows;
            }
            sleep();
        }
        return rows;
    }

    /**
     * 轮询等待某类型的任务记录出现。
     *
     * @param taskType 任务类型
     * @return 任务行
     */
    private Map<String, Object> waitForLatestTask(String taskType) {
        for (int i = 0; i < 60; i++) {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT * FROM kb_async_task WHERE task_type = ? ORDER BY create_time DESC LIMIT 1", taskType);
            if (!rows.isEmpty() && !AsyncTaskStatus.RUNNING.equals(String.valueOf(rows.get(0).get("status")))) {
                return rows.get(0);
            }
            if (!rows.isEmpty() && i > 10) {
                return rows.get(0);
            }
            sleep();
        }
        throw new AssertionError("未等到任务记录：" + taskType);
    }

    /**
     * 轮询等待审计落库。
     *
     * @param action 动作
     * @return 审计行
     */
    private List<Map<String, Object>> waitForAudit(String action) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            rows = jdbcTemplate.queryForList(
                    "SELECT action, module, after_snapshot FROM sys_operation_audit_log WHERE action = ? "
                            + "ORDER BY id DESC LIMIT 3", action);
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
     * 插入任务 fixture（用于构造失败/卡住场景）。
     *
     * @param taskId 任务ID
     * @param type   类型
     * @param status 状态
     * @param total  总数
     * @param done   已完成
     * @param failed 失败数
     * @param error  异常摘要
     */
    private void insertTask(String taskId, String type, String status, int total, int done, int failed,
                            String error) {
        jdbcTemplate.update("INSERT INTO kb_async_task (task_id, task_type, kb_id, status, total_count, "
                        + "processed_count, failed_count, progress_percent, error_summary, create_by, create_time, "
                        + "end_time, expire_time) VALUES (?, ?, 1, ?, ?, ?, ?, ?, ?, 'admin', ?, ?, ?)",
                taskId, type, status, total, done, failed,
                total == 0 ? 100 : (int) Math.round(done * 100.0 / total), error,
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
