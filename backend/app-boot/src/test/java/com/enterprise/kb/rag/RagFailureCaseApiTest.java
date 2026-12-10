package com.enterprise.kb.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P3-11】失败案例挖掘接口端到端集成测试。
 *
 * <p>覆盖需求指定事项：<b>无权限用户 20002</b>、<b>管理员看全量 / 知识库管理员只看自己范围</b>、
 * <b>多条件筛选</b>、<b>CSV 导出字段脱敏</b>、<b>审计自动生成</b>；
 * 另覆盖导出条数上限（真实插入 1001 条触发拒绝）。</p>
 *
 * <p>数据准备：直接播种检索历史与反馈两张表（本功能只读），时间统一落在用例开始之后，
 * 保证统计窗口内只有本用例的数据。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.storage.bucket=kb-documents-test",
        "kb.rag.trace.enabled=false",
        "kb.rag.cache.key-prefix=kb:rag:cache:f11"
})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("P3-11：失败案例挖掘（集成：权限 + 数据权限 + 筛选 + CSV 脱敏 + 上限）")
@org.junit.jupiter.api.Tag("integration")
class RagFailureCaseApiTest {

    /** 管理员私有知识库 */
    private static final long KB_ADMIN = 9997L;

    /** 知识库管理员私有知识库 */
    private static final long KB_MANAGER = 9998L;

    /** 导出上限专用知识库（隔离，避免影响其它断言） */
    private static final long KB_LIMIT = 9999L;

    private static final long MANAGER_USER_ID = 9941L;

    private static final String MANAGER_USERNAME = "p311_kb_manager";

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 导出上限用例的行数（> 1000） */
    private static final int LIMIT_ROWS = 1001;

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    private LocalDateTime windowStart;
    private String windowStartText;
    private String windowEndText;
    /** 导出上限用例的独立时间窗口（与主窗口不重叠，避免污染其它断言） */
    private String capStartText;
    private String capEndText;

    private long adminId;

    @BeforeAll
    void prepare() throws Exception {
        clean();
        adminId = userId("admin");
        windowStart = LocalDateTime.now();
        windowStartText = windowStart.format(TIME_FORMAT);
        // 主窗口：只覆盖 s1~s7；上限用例的 1001 条放在 +300s 的独立窗口内
        windowEndText = windowStart.plusSeconds(120).format(TIME_FORMAT);
        capStartText = windowStart.plusSeconds(250).format(TIME_FORMAT);
        capEndText = windowStart.plusSeconds(400).format(TIME_FORMAT);

        jdbcTemplate.update("INSERT INTO kb_knowledge_base (id, name, description, owner_id, visibility, status) "
                + "VALUES (?, 'P3-11管理员库', 'P3-11', ?, 0, 1)", KB_ADMIN, adminId);
        jdbcTemplate.update("INSERT INTO kb_knowledge_base (id, name, description, owner_id, visibility, status) "
                + "VALUES (?, 'P3-11知识库管理员库', 'P3-11', ?, 0, 1)", KB_MANAGER, MANAGER_USER_ID);
        jdbcTemplate.update("INSERT INTO kb_knowledge_base (id, name, description, owner_id, visibility, status) "
                + "VALUES (?, 'P3-11导出上限库', 'P3-11', ?, 0, 1)", KB_LIMIT, adminId);

        jdbcTemplate.update("INSERT INTO sys_user (id, username, password, nickname, status, create_time, "
                        + "update_time, deleted) SELECT ?, ?, password, 'P3-11知识库管理员', 1, NOW(), NOW(), 0 "
                        + "FROM sys_user WHERE id = 1", MANAGER_USER_ID, MANAGER_USERNAME);
        jdbcTemplate.update("INSERT INTO sys_user_role (id, user_id, role_id) VALUES (?, ?, 2)",
                9_410_000_000_000_001L, MANAGER_USER_ID);

        // 案例集合（管理员视角共 6 条：s1 fail、s2 partial_fail、s3 点踩、s5 fail、s6 点踩、s7 partial_fail）
        insertHistory(1L, "[9997]", "fail", "年假有几天", windowStart.plusSeconds(10));
        insertHistory(2L, "[9997]", "partial_fail", "报销流程", windowStart.plusSeconds(20));
        insertHistory(3L, "[9997]", "success", "年假申请条件", windowStart.plusSeconds(30));
        insertHistory(4L, "[9997]", "success", "普通查询", windowStart.plusSeconds(40));
        insertHistory(5L, "[9998]", "fail", "考勤规则", windowStart.plusSeconds(50));
        insertHistory(6L, "[9998]", "success", "年假和考勤", windowStart.plusSeconds(60));
        insertHistory(7L, "[9997,9998]", "partial_fail", "跨库检索", windowStart.plusSeconds(70));

        // 反馈：s1 点踩、s2 无、s3 点踩、s4 点赞、s5 无、s6 点踩、s7 无
        insertFeedback(1L, 1L, "dislike", "召回不相关");
        insertFeedback(3L, 3L, "dislike", "缺少关键条款");
        insertFeedback(4L, 4L, "like", null);
        insertFeedback(6L, 6L, "dislike", "答非所问");

        // 导出上限：1001 条（独立知识库 + 独立时间窗口，与主窗口不重叠）
        List<Object[]> batch = new ArrayList<>();
        for (int i = 0; i <= LIMIT_ROWS; i++) {
            batch.add(new Object[]{historyId(1000L + i), adminId, "[9999]", "CAPTEST-" + i, "fail",
                    windowStart.plusSeconds(300) });
        }
        jdbcTemplate.batchUpdate("INSERT INTO kb_rag_query_history (id, user_id, kb_ids, query_text, top_k, "
                + "min_score, search_mode, elapsed_ms, status, chunk_count, chunk_summary, create_time) "
                + "VALUES (?, ?, ?, ?, 5, 0.2, 'single', 100, ?, 0, NULL, ?)", batch);
    }

    @AfterAll
    void tearDown() {
        clean();
    }

    // ==================================================================
    // 权限
    // ==================================================================

    @Test
    @DisplayName("TC-FI1：无 rag:quality:view 权限 → 20002（预览与导出都拒绝）")
    void viewerShouldBeRejected() throws Exception {
        String viewer = login("viewer", "123456");
        mockMvc.perform(cases("/page", viewer).param("current", "1").param("size", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20002));
        mockMvc.perform(cases("/export", viewer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20002));
    }

    // ==================================================================
    // 案例口径与多条件筛选
    // ==================================================================

    @Test
    @DisplayName("TC-FI2：案例口径 = 检索失败 或 点踩（success+点赞 不算案例）")
    void casesShouldBeFailureOrDislikeUnion() throws Exception {
        String admin = login("admin", "123456");
        JsonNode page = data(cases("/page", admin).param("current", "1").param("size", "50"));

        assertThat(page.path("total").asLong()).as("s1/s2/s3/s5/s6/s7 共 6 条").isEqualTo(6L);
        List<String> queries = new ArrayList<>();
        page.path("records").forEach(node -> queries.add(node.path("queryText").asText()));
        assertThat(queries).as("普通查询（success+点赞）不应出现").doesNotContain("普通查询");
        assertThat(queries).contains("年假有几天", "报销流程", "年假申请条件", "考勤规则", "年假和考勤", "跨库检索");
        // 字段完整性 + 脱敏：不含用户隐私字段
        JsonNode first = page.path("records").get(0);
        assertThat(first.has("kbNames")).isTrue();
        assertThat(first.has("userId")).isFalse();
        assertThat(first.has("kbIdsJson")).as("原始 JSON 串不应外泄").isFalse();
    }

    @Test
    @DisplayName("TC-FI3：多条件组合筛选（状态 / 反馈类型 / 关键词 / 知识库多选）")
    void combinedFiltersShouldWork() throws Exception {
        String admin = login("admin", "123456");

        // 状态=fail → s1、s5
        JsonNode failOnly = data(cases("/page", admin).param("status", "fail")
                .param("current", "1").param("size", "50"));
        assertThat(failOnly.path("total").asLong()).isEqualTo(2L);

        // 反馈类型=dislike → s1、s3、s6
        JsonNode dislikeOnly = data(cases("/page", admin).param("feedbackType", "dislike")
                .param("current", "1").param("size", "50"));
        assertThat(dislikeOnly.path("total").asLong()).isEqualTo(3L);

        // 关键词「年假」→ s1、s3、s6
        JsonNode keyword = data(cases("/page", admin).param("keyword", "年假")
                .param("current", "1").param("size", "50"));
        assertThat(keyword.path("total").asLong()).isEqualTo(3L);

        // 知识库多选（逗号分隔绑定 List<Long>）→ 含 9997 的案例 s1、s2、s3、s7
        JsonNode kbFilter = data(cases("/page", admin).param("kbIds", KB_ADMIN + ",9998")
                .param("current", "1").param("size", "50"));
        assertThat(kbFilter.path("total").asLong()).as("两个库的案例并集 = 6").isEqualTo(6L);

        JsonNode kbOnlyAdmin = data(cases("/page", admin).param("kbIds", String.valueOf(KB_ADMIN))
                .param("current", "1").param("size", "50"));
        assertThat(kbOnlyAdmin.path("total").asLong()).isEqualTo(4L);

        // 组合：状态=fail + 关键词=年假 → s1
        JsonNode combined = data(cases("/page", admin).param("status", "fail").param("keyword", "年假")
                .param("current", "1").param("size", "50"));
        assertThat(combined.path("total").asLong()).isEqualTo(1L);
        assertThat(combined.path("records").get(0).path("queryText").asText()).isEqualTo("年假有几天");
    }

    @Test
    @DisplayName("TC-FI4：非法筛选值 → 10001（状态、反馈类型）")
    void invalidFiltersShouldBeRejected() throws Exception {
        String admin = login("admin", "123456");
        mockMvc.perform(cases("/page", admin).param("status", "success")
                        .param("current", "1").param("size", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001));
        mockMvc.perform(cases("/page", admin).param("feedbackType", "hate")
                        .param("current", "1").param("size", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001));
    }

    // ==================================================================
    // 数据权限
    // ==================================================================

    @Test
    @DisplayName("TC-FI5：知识库管理员只看自己可读范围（看不到管理员私有库案例）")
    void managerShouldOnlySeeOwnScope() throws Exception {
        String manager = login(MANAGER_USERNAME, "123456");
        JsonNode page = data(cases("/page", manager).param("current", "1").param("size", "50"));

        // 可读范围含 9998：s5、s6、s7 共 3 条
        assertThat(page.path("total").asLong()).isEqualTo(3L);
        List<String> queries = new ArrayList<>();
        page.path("records").forEach(node -> queries.add(node.path("queryText").asText()));
        assertThat(queries).containsExactlyInAnyOrder("考勤规则", "年假和考勤", "跨库检索");

        // 跨库案例（s7 命中 9997+9998）在管理员视角看得到 9997，在管理者视角必须被裁掉
        JsonNode crossKb = null;
        for (JsonNode node : page.path("records")) {
            if ("跨库检索".equals(node.path("queryText").asText())) {
                crossKb = node;
            }
        }
        assertThat(crossKb).isNotNull();
        assertThat(crossKb.path("kbIds").size()).as("无权知识库必须被裁掉").isEqualTo(1);
        assertThat(crossKb.path("kbIds").get(0).asLong()).isEqualTo(KB_MANAGER);
        assertThat(crossKb.path("kbNames").get(0).asText()).isEqualTo("P3-11知识库管理员库");
    }

    // ==================================================================
    // CSV 导出
    // ==================================================================

    @Test
    @DisplayName("TC-FI6：CSV 导出 —— BOM + 表头 + 内容脱敏（不含隐私与正文）")
    void exportShouldProduceMaskedCsv() throws Exception {
        String admin = login("admin", "123456");
        String csv = csvBody(cases("/export", admin));

        assertThat(csv).startsWith("\uFEFF");
        assertThat(csv).contains("query,知识库名称,知识库ID,检索状态,标签,反馈类型,用户评语,检索时间,chunk摘要");
        assertThat(csv).contains("年假有几天");
        assertThat(csv).contains("P3-11管理员库");
        assertThat(csv).contains("dislike");
        assertThat(csv).contains("召回不相关");
        // 脱敏校验：不含用户隐私字段与文档正文；上限用例的数据在另一个时间窗口，不应出现
        assertThat(csv).doesNotContain("userId").doesNotContain("admin").doesNotContain("operator");
        assertThat(csv).doesNotContain("CAPTEST");
        // 行数 = 表头 + 6 条案例
        String[] lines = csv.substring(1).split("\n");
        assertThat(lines.length).as("1 行表头 + 6 条数据").isEqualTo(7);
    }

    @Test
    @DisplayName("TC-FI7：导出超过 1000 条 → 10001 明确拒绝（不静默截断）")
    void exportOverLimitShouldBeRejected() throws Exception {
        String admin = login("admin", "123456");
        mockMvc.perform(get("/api/rag/failure-case/export")
                        .param("startTime", capStartText)
                        .param("endTime", capEndText)
                        .param("keyword", "CAPTEST")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001));
    }

    @Test
    @DisplayName("TC-FI8：导出在管理员范围内只含自己范围的案例（知识库管理员）")
    void exportShouldRespectScope() throws Exception {
        String manager = login(MANAGER_USERNAME, "123456");
        String csv = csvBody(cases("/export", manager));

        assertThat(csv).contains("P3-11知识库管理员库");
        assertThat(csv).as("不得导出无权知识库").doesNotContain("P3-11管理员库");
        assertThat(csv).doesNotContain("年假有几天");
    }

    // ==================================================================
    // 查询保护与审计
    // ==================================================================

    @Test
    @DisplayName("TC-FI9：时间范围超过 90 天 → 10001")
    void oversizedRangeShouldBeRejected() throws Exception {
        String admin = login("admin", "123456");
        String start = LocalDateTime.now().minusDays(120).format(TIME_FORMAT);
        // 注意：不能复用 cases()（它已带 startTime，再 param 会变成"两个值"从而绑定到第一个）
        mockMvc.perform(get("/api/rag/failure-case/page")
                        .param("startTime", start)
                        .param("endTime", windowEndText)
                        .param("current", "1")
                        .param("size", "10")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001));
    }

    @Test
    @DisplayName("TC-FI10：查询与导出自动生成审计日志")
    void shouldWriteAuditLog() throws Exception {
        String admin = login("admin", "123456");
        data(cases("/page", admin).param("current", "1").param("size", "10"));
        csvBody(cases("/export", admin));

        long deadline = System.currentTimeMillis() + 40_000L;
        Integer pageAudit = 0;
        Integer exportAudit = 0;
        while (System.currentTimeMillis() < deadline) {
            pageAudit = auditCount("RAG_FAILURE_CASE_PAGE");
            exportAudit = auditCount("RAG_FAILURE_CASE_EXPORT");
            if (pageAudit > 0 && exportAudit > 0) {
                break;
            }
            Thread.sleep(200L);
        }
        assertThat(pageAudit).as("预览应写审计").isGreaterThan(0);
        assertThat(exportAudit).as("导出应写审计").isGreaterThan(0);
    }

    // ==================================================================
    // 测试辅助
    // ==================================================================

    /**
     * 构造失败案例请求（默认带本用例时间窗口）。
     *
     * @param path  接口路径（/page 或 /export）
     * @param token 令牌
     * @return 请求构造器
     */
    private MockHttpServletRequestBuilder cases(String path, String token) {
        return get("/api/rag/failure-case" + path)
                .param("startTime", windowStartText)
                .param("endTime", windowEndText)
                .header("Authorization", "Bearer " + token);
    }

    /**
     * 取响应体文本（CSV）。
     *
     * @param builder 请求构造器
     * @return CSV 文本
     * @throws Exception 请求异常
     */
    private String csvBody(MockHttpServletRequestBuilder builder) throws Exception {
        MvcResult result = mockMvc.perform(builder)
                .andExpect(status().isOk())
                .andReturn();
        assertThat(result.getResponse().getContentType()).contains("text/csv");
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    /**
     * 审计条数。
     *
     * @param action 动作
     * @return 条数
     */
    private int auditCount(String action) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM sys_operation_audit_log WHERE action = ? AND module = 'RETRIEVAL' "
                        + "AND operate_time >= ?", Integer.class, action, windowStart);
        return count == null ? 0 : count;
    }

    /**
     * 播种一条检索历史。
     *
     * @param seq        序号
     * @param kbIdsJson  知识库JSON
     * @param status     状态
     * @param query      query
     * @param createTime 创建时间
     */
    private void insertHistory(long seq, String kbIdsJson, String status, String query,
                               LocalDateTime createTime) {
        jdbcTemplate.update("INSERT INTO kb_rag_query_history (id, user_id, kb_ids, query_text, top_k, "
                        + "min_score, search_mode, elapsed_ms, status, chunk_count, chunk_summary, create_time) "
                        + "VALUES (?, ?, ?, ?, 5, 0.2, 'single', 120, ?, 2, "
                        + "'chunkId=1,docId=1,kbId=1,score=0.9', ?)",
                historyId(seq), adminId, kbIdsJson, query, status, createTime);
    }

    /**
     * 播种一条反馈。
     *
     * @param seq        序号
     * @param historySeq 关联历史序号
     * @param type       类型
     * @param comment    评语
     */
    private void insertFeedback(long seq, long historySeq, String type, String comment) {
        jdbcTemplate.update("INSERT INTO kb_rag_query_feedback (id, query_history_id, user_id, feedback_type, "
                        + "feedback_comment, create_time, update_time) VALUES (?, ?, ?, ?, ?, ?, ?)",
                feedbackId(seq), historyId(historySeq), adminId, type, comment,
                windowStart.plusSeconds(1), windowStart.plusSeconds(1));
    }

    /**
     * 历史ID。
     *
     * @param seq 序号
     * @return ID
     */
    private long historyId(long seq) {
        return 7_410_000_000_000_000L + seq;
    }

    /**
     * 反馈ID。
     *
     * @param seq 序号
     * @return ID
     */
    private long feedbackId(long seq) {
        return 7_420_000_000_000_000L + seq;
    }

    /**
     * 查询用户ID。
     *
     * @param username 用户名
     * @return 用户ID
     */
    private long userId(String username) {
        Long id = jdbcTemplate.queryForObject("SELECT id FROM sys_user WHERE username = ?", Long.class, username);
        assertThat(id).as("内置账号 %s 必须存在", username).isNotNull();
        return id;
    }

    /**
     * 发起请求并取 data 节点（断言 code=0）。
     *
     * @param builder 请求构造器
     * @return data 节点
     * @throws Exception 请求异常
     */
    private JsonNode data(MockHttpServletRequestBuilder builder) throws Exception {
        MvcResult result = mockMvc.perform(builder)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }

    /**
     * 清理本用例播种的数据。
     */
    private void clean() {
        jdbcTemplate.update("DELETE FROM kb_rag_query_feedback WHERE id >= ? AND id < ?",
                7_420_000_000_000_000L, 7_430_000_000_000_000L);
        jdbcTemplate.update("DELETE FROM kb_rag_query_history WHERE id >= ? AND id < ?",
                7_410_000_000_000_000L, 7_420_000_000_000_000L);
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id IN (?, ?, ?)", KB_ADMIN, KB_MANAGER, KB_LIMIT);
        jdbcTemplate.update("DELETE FROM sys_user_role WHERE user_id = ?", MANAGER_USER_ID);
        jdbcTemplate.update("DELETE FROM sys_user WHERE id = ?", MANAGER_USER_ID);
    }

    /**
     * 登录取令牌。
     *
     * @param username 用户名
     * @param password 密码
     * @return JWT
     * @throws Exception 请求异常
     */
    private String login(String username, String password) throws Exception {
        String body = mockMvc.perform(post("/api/auth/login")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data").path("token").asText();
    }
}
