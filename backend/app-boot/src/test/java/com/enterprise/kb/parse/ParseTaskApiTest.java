package com.enterprise.kb.parse;

import com.enterprise.kb.parse.entity.KbDocumentParseDl;
import com.enterprise.kb.parse.mapper.KbDocumentParseDlMapper;
import com.enterprise.kb.parse.service.ParseTaskScheduler;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import com.enterprise.kb.storage.ObjectStorageClient;
import com.enterprise.kb.storage.StorageProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P2-16】解析任务后台管理接口验收测试（TC-P3 / TC-P5）。
 *
 * <p>覆盖：普通任务手动重试、死信手动重试（含幂等）、非管理员访问全部接口返回 20002、
 * 以及"读接口不产生审计日志、写接口产生审计日志"的取舍验证。</p>
 *
 * <p>测试默认关闭解析任务调度（见 {@code src/test/resources/application.properties}），
 * 本类显式打开并把派发间隔调到 1 小时（关掉后台定时器），由用例手动派发保证确定性。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.parse.task.enabled=true",
        "kb.parse.task.dispatch-interval-ms=3600000",
        "kb.parse.task.max-retry=2",
        "kb.parse.task.retry-backoff-seconds=1",
        "kb.minio.bucket=kb-documents-test"
})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("P2-16：解析任务后台管理接口")
@org.junit.jupiter.api.Tag("integration")
class ParseTaskApiTest {

    private static final long PRIVATE_KB_ID = 1L;

    private static final int AWAIT_SECONDS = 30;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ParseTaskScheduler scheduler;

    @Autowired
    private KbDocumentParseDlMapper deadLetterMapper;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private ObjectStorageClient storageClient;

    @Autowired
    private StorageProperties storageProperties;

    /** 本次测试创建的文档ID，用于逐条清理 */
    private final List<Long> createdDocumentIds = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        for (Long documentId : createdDocumentIds) {
            jdbcTemplate.update("DELETE FROM kb_document_parse_task WHERE doc_id = ?", documentId);
            jdbcTemplate.update("DELETE FROM kb_document_parse_dl WHERE doc_id = ?", documentId);
            jdbcTemplate.update("DELETE FROM kb_chunk WHERE doc_id = ?", documentId);
            jdbcTemplate.update("DELETE FROM kb_document WHERE id = ?", documentId);
            redisTemplate.opsForList().remove("parse:task:queue", 0, String.valueOf(documentId));
            redisTemplate.opsForZSet().remove("parse:task:delayed", String.valueOf(documentId));
            redisTemplate.delete("parse:task:lock:" + documentId);
        }
        createdDocumentIds.clear();
        jdbcTemplate.update(
                "UPDATE kb_knowledge_base SET doc_count = "
                        + "(SELECT COUNT(*) FROM kb_document WHERE kb_id = ? AND deleted = 0) WHERE id = ?",
                PRIVATE_KB_ID, PRIVATE_KB_ID);
    }

    @AfterAll
    void tearDown() {
        wipeTestBucket();
    }

    // ==================================================================
    // TC-P3：普通任务手动重试
    // ==================================================================

    @Test
    @DisplayName("TC-P3：普通任务手动重试会重置重试计数与错误现场，并真的被重新调度成功")
    void manualRetryShouldResetAndRequeue() throws Exception {
        String admin = login("admin", "123456");
        long documentId = uploadText(admin, "P2-16手动重试.txt", "手动重试验证内容。\n\n第二段内容。");
        Long taskId = taskIdOf(documentId);

        // 制造失败现场：可重试失败 + 已重试 2 次 + 有错误信息与堆栈
        jdbcTemplate.update("UPDATE kb_document_parse_task SET task_status = 3, retry_count = 2, "
                        + "error_msg = '旧的失败原因', error_stack = '旧的堆栈', next_execute_time = ? WHERE id = ?",
                java.time.LocalDateTime.now().plusHours(1), taskId);

        mockMvc.perform(post("/api/parse/task/" + taskId + "/retry")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.taskStatus").value(0))
                .andExpect(jsonPath("$.data.statusDesc").value("排队中"))
                .andExpect(jsonPath("$.data.retryCount").value(0))
                .andExpect(jsonPath("$.data.docId").value(documentId))
                .andExpect(jsonPath("$.data.docName").value("P2-16手动重试.txt"));

        Map<String, Object> reset = taskRow(documentId);
        assertThat(reset.get("task_status")).isEqualTo(0);
        assertThat(reset.get("retry_count")).isEqualTo(0);
        assertThat(reset.get("error_msg")).isNull();
        assertThat(reset.get("error_stack")).isNull();

        // 重新入队有效：手动派发一轮后任务真的跑成功
        scheduler.dispatchOnce();
        awaitTaskStatus(documentId, 2);
    }

    @Test
    @DisplayName("TC-P3：运行中的任务不允许手动重试（避免重置掉正在执行那次的重试预算）")
    void manualRetryShouldRejectRunningTask() throws Exception {
        String admin = login("admin", "123456");
        long documentId = uploadText(admin, "P2-16运行中.txt", "运行中不允许重置。");
        Long taskId = taskIdOf(documentId);
        jdbcTemplate.update("UPDATE kb_document_parse_task SET task_status = 1 WHERE id = ?", taskId);

        mockMvc.perform(post("/api/parse/task/" + taskId + "/retry")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("正在执行中")));
    }

    // ==================================================================
    // TC-P3：死信手动重试
    // ==================================================================

    @Test
    @DisplayName("TC-P3：死信手动重试删除死信记录、复活任务并重新入队；重复点击幂等")
    void manualDeadLetterRetryShouldReviveAndBeIdempotent() throws Exception {
        String admin = login("admin", "123456");
        long documentId = uploadText(admin, "P2-16死信复活.txt", "死信复活验证内容。\n\n第二段。");
        Long taskId = taskIdOf(documentId);

        // 构造死信现场：任务置 5 + 死信表一行
        jdbcTemplate.update("UPDATE kb_document_parse_task SET task_status = 5, retry_count = 2, "
                + "error_msg = '已达最大重试次数(2)，已转入死信', next_execute_time = NULL WHERE id = ?", taskId);
        KbDocumentParseDl dead = new KbDocumentParseDl();
        dead.setTaskId(taskId);
        dead.setDocId(documentId);
        dead.setKbId(PRIVATE_KB_ID);
        dead.setRetryCount(2);
        dead.setMaxRetry(2);
        dead.setErrorMsg("已达最大重试次数(2)，已转入死信；最后一次失败：模拟解析失败");
        dead.setErrorStack("java.lang.IllegalStateException: 模拟解析失败");
        deadLetterMapper.insert(dead);

        // 死信列表与详情可查（含完整堆栈）
        mockMvc.perform(get("/api/parse/dl/list").param("docId", String.valueOf(documentId))
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.records[0].id").value(dead.getId()))
                .andExpect(jsonPath("$.data.records[0].docName").value("P2-16死信复活.txt"))
                .andExpect(jsonPath("$.data.records[0].retryCount").value(2));
        mockMvc.perform(get("/api/parse/dl/" + dead.getId()).header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.errorStack").value(org.hamcrest.Matchers.containsString("IllegalStateException")));

        // 手动重试死信：删除死信行 + 任务复活为排队
        mockMvc.perform(post("/api/parse/dl/" + dead.getId() + "/retry")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.taskStatus").value(0))
                .andExpect(jsonPath("$.data.retryCount").value(0));

        assertThat(deadLetterCount(documentId)).as("死信记录应已被删除").isZero();
        Map<String, Object> revived = taskRow(documentId);
        assertThat(revived.get("task_status")).isEqualTo(0);
        assertThat(revived.get("retry_count")).isEqualTo(0);
        assertThat(revived.get("error_msg")).isNull();

        // 幂等：同一条死信再次重试 → 记录不存在（10003），且任务状态不被破坏
        mockMvc.perform(post("/api/parse/dl/" + dead.getId() + "/retry")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10003));

        // 复活后能被真实调度并成功
        scheduler.dispatchOnce();
        awaitTaskStatus(documentId, 2);
    }

    // ==================================================================
    // TC-P5：权限
    // ==================================================================

    @Test
    @DisplayName("TC-P5：普通（只读）账号访问全部接口均返回 20002，且不改变任何状态")
    void viewerShouldBeRejectedOnAllEndpoints() throws Exception {
        String admin = login("admin", "123456");
        long documentId = uploadText(admin, "P2-16权限.txt", "权限验证内容。");
        Long taskId = taskIdOf(documentId);
        KbDocumentParseDl dead = new KbDocumentParseDl();
        dead.setTaskId(taskId);
        dead.setDocId(documentId);
        dead.setKbId(PRIVATE_KB_ID);
        dead.setRetryCount(1);
        dead.setMaxRetry(2);
        dead.setErrorMsg("权限验证用死信");
        deadLetterMapper.insert(dead);

        String viewer = login("viewer", "123456");

        mockMvc.perform(get("/api/parse/task/list").header("Authorization", "Bearer " + viewer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20002));
        mockMvc.perform(get("/api/parse/task/" + taskId).header("Authorization", "Bearer " + viewer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20002));
        mockMvc.perform(post("/api/parse/task/" + taskId + "/retry").header("Authorization", "Bearer " + viewer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20002));
        mockMvc.perform(get("/api/parse/dl/list").header("Authorization", "Bearer " + viewer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20002));
        mockMvc.perform(get("/api/parse/dl/" + dead.getId()).header("Authorization", "Bearer " + viewer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20002));
        mockMvc.perform(post("/api/parse/dl/" + dead.getId() + "/retry").header("Authorization", "Bearer " + viewer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20002));

        // 被拦截时不能有任何状态变化
        assertThat(taskRow(documentId).get("task_status")).isEqualTo(0);
        assertThat(deadLetterCount(documentId)).isEqualTo(1);
    }

    // ==================================================================
    // 审计埋点取舍：读接口不产生审计日志，写接口产生
    // ==================================================================

    @Test
    @DisplayName("P2-16：list/detail 读接口不产生审计日志，POST 重试接口产生一条")
    void readEndpointsShouldNotWriteAuditLog() throws Exception {
        String admin = login("admin", "123456");
        long documentId = uploadText(admin, "P2-16审计.txt", "审计埋点验证内容。");
        long taskId = taskIdOf(documentId);

        // 审计是异步落库的，先等到计数稳定，避免上一个用例尚未落库的记录污染基线
        long beforeList = stableAuditCount("TASK", "RETRY");
        for (int i = 0; i < 3; i++) {
            mockMvc.perform(get("/api/parse/task/list").header("Authorization", "Bearer " + admin))
                    .andExpect(jsonPath("$.code").value(0));
            mockMvc.perform(get("/api/parse/task/" + taskId).header("Authorization", "Bearer " + admin))
                    .andExpect(jsonPath("$.code").value(0));
            mockMvc.perform(get("/api/parse/dl/list").header("Authorization", "Bearer " + admin))
                    .andExpect(jsonPath("$.code").value(0));
        }
        assertThat(stableAuditCount("TASK", "RETRY"))
                .as("读接口刻意不埋点，审计表不应被查询流量灌满")
                .isEqualTo(beforeList);

        // 写接口：重试成功后应异步落一条审计记录
        mockMvc.perform(post("/api/parse/task/" + taskId + "/retry")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(jsonPath("$.code").value(0));
        long deadline = System.currentTimeMillis() + 10_000L;
        long after = beforeList;
        while (System.currentTimeMillis() < deadline && after <= beforeList) {
            after = auditCount("TASK", "RETRY");
            if (after > beforeList) {
                break;
            }
            Thread.sleep(100L);
        }
        assertThat(after).as("写接口应产生审计记录").isGreaterThan(beforeList);
    }

    // ==================================================================
    // 测试辅助
    // ==================================================================

    /**
     * 读取任务行的关键列。
     *
     * @param documentId 文档ID
     * @return 列名 → 值
     */
    private Map<String, Object> taskRow(long documentId) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT id, task_status, retry_count, max_retry, next_execute_time, error_msg, error_stack "
                        + "FROM kb_document_parse_task WHERE doc_id = ?", documentId);
        assertThat(rows).as("应存在解析任务 docId=%s", documentId).isNotEmpty();
        return rows.get(0);
    }

    /**
     * 取任务ID。
     *
     * @param documentId 文档ID
     * @return 任务ID
     */
    private Long taskIdOf(long documentId) {
        return jdbcTemplate.queryForObject(
                "SELECT id FROM kb_document_parse_task WHERE doc_id = ?", Long.class, documentId);
    }

    /**
     * 死信条数。
     *
     * @param documentId 文档ID
     * @return 条数
     */
    private int deadLetterCount(long documentId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM kb_document_parse_dl WHERE doc_id = ?", Integer.class, documentId);
        return count == null ? 0 : count;
    }

    /**
     * 审计日志条数。
     *
     * @param module 模块
     * @param action 操作类型
     * @return 条数
     */
    private long auditCount(String module, String action) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM sys_operation_audit_log WHERE module = ? AND action = ?",
                Long.class, module, action);
        return count == null ? 0L : count;
    }

    /**
     * 等待审计计数稳定后再返回（审计是异步落库的）。
     *
     * @param module 模块
     * @param action 操作类型
     * @return 稳定后的条数
     * @throws InterruptedException 等待被中断
     */
    private long stableAuditCount(String module, String action) throws InterruptedException {
        long previous = auditCount(module, action);
        for (int i = 0; i < 10; i++) {
            Thread.sleep(300L);
            long current = auditCount(module, action);
            if (current == previous) {
                return current;
            }
            previous = current;
        }
        return previous;
    }

    /**
     * 轮询等待任务进入指定状态。
     *
     * @param documentId 文档ID
     * @param expected   期望状态
     * @throws InterruptedException 等待被中断
     */
    private void awaitTaskStatus(long documentId, int expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + AWAIT_SECONDS * 1000L;
        Object status = null;
        while (System.currentTimeMillis() < deadline) {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT task_status FROM kb_document_parse_task WHERE doc_id = ?", documentId);
            if (!rows.isEmpty()) {
                status = rows.get(0).get("task_status");
                if (((Number) status).intValue() == expected) {
                    return;
                }
            }
            Thread.sleep(50L);
        }
        throw new AssertionError("等待任务状态 " + expected + " 超时，最后状态=" + status);
    }

    /**
     * 上传文本文件并登记待清理的文档ID。
     *
     * @param token    令牌
     * @param fileName 文件名
     * @param content  内容
     * @return 文档ID
     * @throws Exception 请求失败
     */
    private long uploadText(String token, String fileName, String content) throws Exception {
        String body = mockMvc.perform(multipart("/api/documents/upload/simple")
                        .file(new MockMultipartFile("file", fileName, "text/plain",
                                content.getBytes(StandardCharsets.UTF_8)))
                        .param("kbId", String.valueOf(PRIVATE_KB_ID))
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long documentId = objectMapper.readTree(body).path("data").path("id").asLong();
        assertThat(documentId).isPositive();
        createdDocumentIds.add(documentId);
        return documentId;
    }

    /**
     * 登录并取令牌。
     *
     * @param username 登录名
     * @param password 密码
     * @return JWT
     * @throws Exception 请求失败
     */
    private String login(String username, String password) throws Exception {
        String body = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data").path("token").asText();
    }

    /**
     * 清空测试桶。
     */
    private void wipeTestBucket() {
        try {
            // 【P2-30】通过统一抽象层清理测试对象，业务/测试侧不再直接依赖 MinIO SDK
            for (String key : storageClient.listObjectKeys(null)) {
                storageClient.delete(key);
            }
        } catch (Exception ex) {
            System.out.println("[ParseTaskApiTest] 清理测试桶失败（忽略）：" + ex.getMessage());
        }
    }
}
