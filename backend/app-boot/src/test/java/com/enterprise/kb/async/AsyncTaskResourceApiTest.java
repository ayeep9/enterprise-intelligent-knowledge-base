package com.enterprise.kb.async;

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
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P2-28】异步任务资源绑定的数据权限验收测试（真实数据库 + 真实接口链路）。
 *
 * <p>覆盖：</p>
 * <ol>
 *     <li>存量任务创建时自动绑定资源（批量恢复 → {@code KB + kbId}）；</li>
 *     <li><b>A 创建的任务，B 无该知识库权限时查询详情返回 30018，并写越权审计</b>；</li>
 *     <li>全局任务（无资源绑定，含历史任务）仅管理员可见；</li>
 *     <li>列表按可见知识库过滤（B 看不到 A 的任务，看得到自己的）；</li>
 *     <li>管理员可查看全部任务。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest
@AutoConfigureMockMvc
@DisplayName("P2-28：异步任务资源绑定数据权限")
@org.junit.jupiter.api.Tag("integration")
class AsyncTaskResourceApiTest {

    /** 测试用的知识库管理员账号（拥有 async:task:list / cancel 权限，但没有 admin 的知识库范围） */
    private static final String MGR_USERNAME = "p228mgr";

    private static final long MGR_USER_ID = 9_280_000_000_000_001L;

    private final List<Long> createdKbIds = new ArrayList<>();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void prepareUser() {
        cleanUser();
        // 密码沿用 admin 的 BCrypt 串（测试账号用同一口令登录），角色给 ROLE_KB_MANAGER(2)
        jdbcTemplate.update("INSERT INTO sys_user (id, username, password, nickname, status, create_time, "
                        + "update_time, deleted) SELECT ?, ?, password, 'P2-28知识库管理员', 1, NOW(), NOW(), 0 "
                        + "FROM sys_user WHERE id = 1",
                MGR_USER_ID, MGR_USERNAME);
        jdbcTemplate.update("INSERT INTO sys_user_role (id, user_id, role_id) VALUES (?, ?, 2)",
                9_280_000_000_000_002L, MGR_USER_ID);
    }

    @AfterEach
    void cleanUp() {
        cleanUser();
        for (Long kbId : createdKbIds) {
            jdbcTemplate.update("DELETE FROM kb_async_message WHERE task_id IN (SELECT task_id FROM kb_async_task "
                    + "WHERE kb_id = ?)", kbId);
            jdbcTemplate.update("DELETE FROM kb_async_task WHERE kb_id = ?", kbId);
            jdbcTemplate.update("DELETE FROM kb_doc_snapshot WHERE kb_id = ?", kbId);
            jdbcTemplate.update("DELETE FROM kb_chunk WHERE kb_id = ?", kbId);
            jdbcTemplate.update("DELETE FROM kb_document WHERE kb_id = ?", kbId);
            jdbcTemplate.update("DELETE FROM kb_member WHERE kb_id = ?", kbId);
            jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id = ?", kbId);
        }
        createdKbIds.clear();
        jdbcTemplate.update("DELETE FROM kb_async_task WHERE task_id LIKE 'p228%'");
    }

    // ==================================================================
    // TC-P1：创建即绑定资源
    // ==================================================================

    @Test
    @DisplayName("TC-P1：批量恢复任务创建时自动绑定 KB + kbId，任务中心列表/详情返回资源信息")
    void shouldBindKbResourceForBatchTask() throws Exception {
        String admin = login("admin", "123456");
        long kbId = createKnowledgeBase(admin, "p228-" + System.nanoTime());
        createdKbIds.add(kbId);
        long docId = upload(admin, kbId, "p228-a.txt", "P2-28 资源绑定验证");
        deleteDocument(admin, docId);

        JsonNode batch = data(post("/api/doc/recycle/batch/restore")
                .header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"ids\":[" + docId + "]}"));
        String taskId = batch.path("asyncTaskId").asText();

        Map<String, Object> row = waitForTask(taskId);
        assertThat(row.get("resource_type")).isEqualTo(AsyncTaskResourceType.KB);
        assertThat(((Number) row.get("resource_id")).longValue()).isEqualTo(kbId);

        JsonNode detail = data(get("/api/async-task/" + taskId).header("Authorization", "Bearer " + admin));
        assertThat(detail.path("resourceType").asText()).isEqualTo(AsyncTaskResourceType.KB);
        assertThat(detail.path("resourceTypeName").asText()).isEqualTo("知识库");
        assertThat(detail.path("resourceId").asLong()).isEqualTo(kbId);

        JsonNode list = data(get("/api/async-task/list")
                .header("Authorization", "Bearer " + admin)
                .param("size", "50"));
        boolean found = false;
        for (JsonNode record : list.path("records")) {
            if (taskId.equals(record.path("taskId").asText())) {
                found = true;
                assertThat(record.path("resourceType").asText()).isEqualTo(AsyncTaskResourceType.KB);
                assertThat(record.path("resourceId").asLong()).isEqualTo(kbId);
            }
        }
        assertThat(found).as("管理员列表应包含该任务").isTrue();
    }

    // ==================================================================
    // TC-P2：越权访问拦截 + 审计
    // ==================================================================

    @Test
    @DisplayName("TC-P2：A 创建知识库任务，B（知识库管理员但无该库权限）查看详情 → 30018 并写越权审计")
    void shouldDenyCrossUserAccess() throws Exception {
        String admin = login("admin", "123456");
        long kbId = createKnowledgeBase(admin, "p228-" + System.nanoTime());
        createdKbIds.add(kbId);
        long docId = upload(admin, kbId, "p228-b.txt", "P2-28 越权验证");
        deleteDocument(admin, docId);
        String taskId = data(post("/api/doc/recycle/batch/restore")
                .header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"ids\":[" + docId + "]}")).path("asyncTaskId").asText();
        waitForTask(taskId);

        // B 拥有 async:task:list（ROLE_KB_MANAGER），但对 A 的知识库没有读权限
        String mgr = login(MGR_USERNAME, "123456");
        mockMvc.perform(get("/api/async-task/" + taskId).header("Authorization", "Bearer " + mgr))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(30018));

        // 越权访问必须留痕（按 taskId 精确定位，避免读到同类用例的审计）
        List<Map<String, Object>> audits = waitForAudit("ASYNC_TASK_ACCESS_DENIED", taskId);
        assertThat(audits).as("越权访问应写入审计").hasSize(1);
        assertThat(String.valueOf(audits.get(0).get("result"))).isEqualTo("FAIL");

        // 取消同样被拦截（知识库管理员不能取消别人库里的任务）
        mockMvc.perform(post("/api/async-task/" + taskId + "/cancel").header("Authorization", "Bearer " + mgr))
                .andExpect(jsonPath("$.code").value(30018));

        // B 的列表里不应出现 A 的任务
        JsonNode mgrList = data(get("/api/async-task/list")
                .header("Authorization", "Bearer " + mgr)
                .param("size", "50"));
        List<String> mgrTaskIds = new ArrayList<>();
        for (JsonNode record : mgrList.path("records")) {
            mgrTaskIds.add(record.path("taskId").asText());
        }
        assertThat(mgrTaskIds).doesNotContain(taskId);

        // 管理员依旧可查看
        data(get("/api/async-task/" + taskId).header("Authorization", "Bearer " + admin));
    }

    @Test
    @DisplayName("TC-P2：B 自己知识库下的任务可正常查看（拦截是按资源而不是按人：任务由管理员创建也可见）")
    void shouldAllowOwnResource() throws Exception {
        String mgr = login(MGR_USERNAME, "123456");
        long kbId = createKnowledgeBase(mgr, "p228-own-" + System.nanoTime());
        createdKbIds.add(kbId);

        // 任务由管理员创建（B 无 doc:recycle:restore 权限），但绑定的是 B 的知识库 → B 应能查看
        String taskId = "p228ownrestask000000000000001";
        jdbcTemplate.update("INSERT INTO kb_async_task (task_id, task_type, kb_id, resource_type, resource_id, "
                        + "status, total_count, processed_count, failed_count, progress_percent, create_by, "
                        + "create_time, end_time, expire_time) VALUES (?, ?, ?, ?, ?, ?, 1, 1, 0, 100, 'admin', ?, ?, ?)",
                taskId, AsyncTaskType.DOC_BATCH_RESTORE, kbId, AsyncTaskResourceType.KB, kbId,
                AsyncTaskStatus.SUCCESS, LocalDateTime.now().minusMinutes(3), LocalDateTime.now().minusMinutes(2),
                LocalDateTime.now().plusDays(30));

        JsonNode detail = data(get("/api/async-task/" + taskId).header("Authorization", "Bearer " + mgr));
        assertThat(detail.path("resourceType").asText()).isEqualTo(AsyncTaskResourceType.KB);
        assertThat(detail.path("resourceId").asLong()).isEqualTo(kbId);

        JsonNode list = data(get("/api/async-task/list")
                .header("Authorization", "Bearer " + mgr)
                .param("size", "50"));
        List<String> ids = new ArrayList<>();
        for (JsonNode record : list.path("records")) {
            ids.add(record.path("taskId").asText());
        }
        assertThat(ids).contains(taskId);
    }

    // ==================================================================
    // TC-P3：全局任务仅管理员可见
    // ==================================================================

    @Test
    @DisplayName("TC-P3：全局任务（无资源绑定，如计数全量重算与历史任务）非管理员 → 30018，管理员 → 200")
    void shouldRestrictGlobalTasksToAdmin() throws Exception {
        String globalTaskId = "p228globaltask000000000000001";
        jdbcTemplate.update("INSERT INTO kb_async_task (task_id, task_type, status, total_count, processed_count, "
                        + "failed_count, progress_percent, create_by, create_time, expire_time) "
                        + "VALUES (?, ?, ?, 10, 1, 0, 10, 'admin', ?, ?)",
                globalTaskId, AsyncTaskType.KB_COUNT_RECALC, AsyncTaskStatus.RUNNING,
                LocalDateTime.now().minusMinutes(2), LocalDateTime.now().plusDays(30));

        String admin = login("admin", "123456");
        JsonNode detail = data(get("/api/async-task/" + globalTaskId).header("Authorization", "Bearer " + admin));
        assertThat(detail.path("resourceType").isNull() || detail.path("resourceType").asText().isEmpty()).isTrue();
        assertThat(detail.path("resourceTypeName").asText()).isEqualTo("全局");

        String mgr = login(MGR_USERNAME, "123456");
        mockMvc.perform(get("/api/async-task/" + globalTaskId).header("Authorization", "Bearer " + mgr))
                .andExpect(jsonPath("$.code").value(30018));

        JsonNode mgrList = data(get("/api/async-task/list")
                .header("Authorization", "Bearer " + mgr)
                .param("size", "50"));
        List<String> ids = new ArrayList<>();
        for (JsonNode record : mgrList.path("records")) {
            ids.add(record.path("taskId").asText());
        }
        assertThat(ids).as("全局任务不应出现在非管理员列表中").doesNotContain(globalTaskId);
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    /** 清理测试账号（用户 + 角色绑定）。 */
    private void cleanUser() {
        jdbcTemplate.update("DELETE FROM sys_user_role WHERE user_id = ?", MGR_USER_ID);
        jdbcTemplate.update("DELETE FROM sys_user WHERE id = ?", MGR_USER_ID);
    }

    /**
     * 轮询等待任务记录出现（批量任务异步执行）。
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
     * 轮询等待"某任务的越权审计"落库（审计是异步写的）。
     *
     * @param action 动作
     * @param taskId 任务ID（用于精确定位，避免读到其他用例的审计）
     * @return 审计行
     */
    private List<Map<String, Object>> waitForAudit(String action, String taskId) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            rows = jdbcTemplate.queryForList(
                    "SELECT action, module, result, error_msg, after_snapshot FROM sys_operation_audit_log "
                            + "WHERE action = ? AND after_snapshot LIKE ? ORDER BY id DESC", action,
                    "%" + taskId + "%");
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

    private long createKnowledgeBase(String token, String name) throws Exception {
        return data(post("/api/knowledge-bases")
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"" + name + "\",\"visibility\":0}")).path("id").asLong();
    }

    private long upload(String token, long kbId, String fileName, String content) throws Exception {
        String body = mockMvc.perform(multipart("/api/documents/upload/simple")
                        .file(new MockMultipartFile("file", fileName, "text/plain",
                                content.getBytes(StandardCharsets.UTF_8)))
                        .param("kbId", String.valueOf(kbId))
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data").path("id").asLong();
    }

    private void deleteDocument(String token, long docId) throws Exception {
        mockMvc.perform(delete("/api/documents/" + docId).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
    }
}
