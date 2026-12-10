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

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P3-10】检索质量看板接口端到端集成测试。
 *
 * <p>覆盖需求指定三件事：<b>无权限用户 403(20002)</b>、<b>管理员看全量 / 知识库管理员只看自己范围</b>、
 * <b>时间范围筛选与聚合口径正确</b>；另覆盖按知识库维度（含多库检索按库各计一次）、
 * 失败分布占比、按日趋势与审计自动生成。</p>
 *
 * <p><b>数据准备方式</b>：统计接口是只读的，因此这里<b>直接播种历史与反馈两张表</b>
 * （而不是真跑一次 RAG 检索）——这样聚合断言可以精确到个位数，也避免把 embedding/Milvus
 * 引入本用例。播种时间统一落在"用例开始之后"，配合只属于本用例的知识库，
 * 保证统计区间内不存在其它用例产生的数据。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.storage.bucket=kb-documents-test",
        "kb.rag.trace.enabled=false",
        "kb.rag.cache.key-prefix=kb:rag:cache:q10"
})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("P3-10：检索质量看板（集成：权限 + 数据权限 + 口径 + 审计）")
@org.junit.jupiter.api.Tag("integration")
class RagQualityStatApiTest {

    /** 管理员私有知识库 */
    private static final long KB_ADMIN = 9995L;

    /** 知识库管理员私有知识库 */
    private static final long KB_MANAGER = 9996L;

    /** 知识库管理员账号（用例内创建） */
    private static final long MANAGER_USER_ID = 9931L;

    private static final String MANAGER_USERNAME = "p310_kb_manager";

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    /** 统计窗口起点：用例开始时间，保证区间内只有本用例播种的数据 */
    private LocalDateTime windowStart;

    private String windowStartText;

    /** 窗口终点（含），比"现在"稍宽一点，避免播种与查询之间的时钟误差 */
    private String windowEndText;

    private long adminId;
    private long viewerId;

    @BeforeAll
    void prepare() throws Exception {
        clean();
        adminId = userId("admin");
        viewerId = userId("viewer");
        windowStart = LocalDateTime.now();
        windowStartText = windowStart.format(TIME_FORMAT);
        windowEndText = windowStart.plusMinutes(2).format(TIME_FORMAT);

        // 知识库：两个私有库，分别归管理员与知识库管理员所有
        jdbcTemplate.update("INSERT INTO kb_knowledge_base (id, name, description, owner_id, visibility, status) "
                + "VALUES (?, 'P3-10管理员库', 'P3-10', ?, 0, 1)", KB_ADMIN, adminId);
        jdbcTemplate.update("INSERT INTO kb_knowledge_base (id, name, description, owner_id, visibility, status) "
                + "VALUES (?, 'P3-10知识库管理员库', 'P3-10', ?, 0, 1)", KB_MANAGER, MANAGER_USER_ID);

        // 知识库管理员账号：复用 admin 的密码哈希，角色 ROLE_KB_MANAGER(2)
        jdbcTemplate.update("INSERT INTO sys_user (id, username, password, nickname, status, create_time, "
                        + "update_time, deleted) SELECT ?, ?, password, 'P3-10知识库管理员', 1, NOW(), NOW(), 0 "
                        + "FROM sys_user WHERE id = 1", MANAGER_USER_ID, MANAGER_USERNAME);
        jdbcTemplate.update("INSERT INTO sys_user_role (id, user_id, role_id) VALUES (?, ?, 2)",
                9_310_000_000_000_001L, MANAGER_USER_ID);

        // 历史：管理员库 3 条（2 成功 1 失败）+ 知识库管理员库 2 条（1 成功 1 部分失败）+ 多库 1 条（成功）
        // 统一播种在"用例开始之后"的整秒偏移上：既保证落在统计窗口内，也保证只有本用例的数据在窗口里
        insertHistory(1L, "[9995]", "success", 120, windowStart.plusSeconds(10), "年假有几天");
        insertHistory(2L, "[9995]", "success", 130, windowStart.plusSeconds(20), "年假怎么申请");
        insertHistory(3L, "[9995]", "fail", 90, windowStart.plusSeconds(30), "报销流程");
        insertHistory(4L, "[9996]", "success", 110, windowStart.plusSeconds(40), "制度有哪些");
        insertHistory(5L, "[9996]", "partial_fail", 200, windowStart.plusSeconds(50), "考勤规则");
        insertHistory(6L, "[9995,9996]", "success", 150, windowStart.plusSeconds(60), "年假和考勤");

        // 反馈：h1 点赞、h2 点踩、h4 点赞
        insertFeedback(11L, 1L, "like", null);
        insertFeedback(12L, 2L, "dislike", "召回内容与问题无关");
        insertFeedback(13L, 4L, "like", null);
    }

    @AfterAll
    void tearDown() {
        clean();
    }

    // ==================================================================
    // 权限
    // ==================================================================

    @Test
    @DisplayName("TC-QI1：无 rag:quality:view 权限的用户访问看板接口返回 20002")
    void viewerShouldBeRejected() throws Exception {
        String viewer = login("viewer", "123456");
        mockMvc.perform(quality("/overview", viewer, windowStartText, windowEndText))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20002));
        mockMvc.perform(quality("/kb-stat", viewer, windowStartText, windowEndText))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20002));
    }

    // ==================================================================
    // 管理员：全量口径
    // ==================================================================

    @Test
    @DisplayName("TC-QI2：管理员总览口径正确（检索量/成功/失败/点赞点踩/点赞率）")
    void adminOverviewShouldMatchSeededData() throws Exception {
        String admin = login("admin", "123456");
        JsonNode data = data(quality("/overview", admin, windowStartText, windowEndText));

        assertThat(data.path("totalCount").asLong()).isEqualTo(6L);
        assertThat(data.path("validCount").asLong()).as("success 4 条").isEqualTo(4L);
        assertThat(data.path("partialFailCount").asLong()).isEqualTo(1L);
        assertThat(data.path("failCount").asLong()).isEqualTo(1L);
        assertThat(data.path("abnormalCount").asLong()).isEqualTo(2L);
        assertThat(data.path("likeCount").asLong()).isEqualTo(2L);
        assertThat(data.path("dislikeCount").asLong()).isEqualTo(1L);
        assertThat(data.path("feedbackCount").asLong()).isEqualTo(3L);
        assertThat(data.path("likeRate").asDouble()).as("2/(2+1)").isEqualTo(0.6667D);
        assertThat(data.path("abnormalRate").asDouble()).as("2/6").isEqualTo(0.3333D);
        assertThat(data.path("days").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(data.path("startTime").asText()).isNotBlank();
    }

    @Test
    @DisplayName("TC-QI3：管理员知识库维度统计 —— 多库检索按命中的每个库各计一次")
    void adminKbStatShouldExplodeMultiKbRows() throws Exception {
        String admin = login("admin", "123456");
        JsonNode rows = data(quality("/kb-stat", admin, windowStartText, windowEndText));

        JsonNode adminKb = findKb(rows, KB_ADMIN);
        JsonNode managerKb = findKb(rows, KB_MANAGER);
        assertThat(adminKb).as("管理员库应出现在统计中").isNotNull();
        assertThat(managerKb).as("知识库管理员库应出现在统计中").isNotNull();

        // 管理员库：h1/h2/h3/h6 → 4 条；反馈 f1(like)、f2(dislike)
        assertThat(adminKb.path("totalCount").asLong()).isEqualTo(4L);
        assertThat(adminKb.path("likeCount").asLong()).isEqualTo(1L);
        assertThat(adminKb.path("dislikeCount").asLong()).isEqualTo(1L);
        assertThat(adminKb.path("likeRate").asDouble()).isEqualTo(0.5D);

        // 知识库管理员库：h4/h5/h6 → 3 条；反馈 f3(like)
        assertThat(managerKb.path("totalCount").asLong()).isEqualTo(3L);
        assertThat(managerKb.path("likeCount").asLong()).isEqualTo(1L);
        assertThat(managerKb.path("dislikeCount").asLong()).isZero();
        assertThat(managerKb.path("likeRate").asDouble()).as("无点踩 → 1.0").isEqualTo(1.0D);
    }

    @Test
    @DisplayName("TC-QI4：管理员失败分布与按日趋势口径正确")
    void adminFailStatAndTrendShouldMatch() throws Exception {
        String admin = login("admin", "123456");

        JsonNode fail = data(quality("/fail-stat", admin, windowStartText, windowEndText));
        assertThat(fail.path("totalCount").asLong()).isEqualTo(6L);
        assertThat(fail.path("successCount").asLong()).isEqualTo(4L);
        assertThat(fail.path("partialFailRate").asDouble()).isEqualTo(0.1667D);
        assertThat(fail.path("failRate").asDouble()).isEqualTo(0.1667D);
        assertThat(fail.path("abnormalRate").asDouble()).isEqualTo(0.3333D);

        JsonNode trend = data(quality("/trend", admin, windowStartText, windowEndText));
        assertThat(trend.size()).as("播种数据都在同一天 → 1 个数据点").isEqualTo(1);
        assertThat(trend.get(0).path("statDate").asText()).isNotBlank();
        assertThat(trend.get(0).path("totalCount").asLong()).isEqualTo(6L);
        assertThat(trend.get(0).path("likeCount").asLong()).isEqualTo(2L);
        assertThat(trend.get(0).path("dislikeCount").asLong()).isEqualTo(1L);
    }

    @Test
    @DisplayName("TC-QI5：时间范围筛选生效（只看最后一条多库检索 → 1 条且无反馈时为 null）")
    void timeRangeFilterShouldApply() throws Exception {
        String admin = login("admin", "123456");
        // 只覆盖 +60s 那条（多库检索），前 5 条与它们的反馈都被排除
        String narrowStart = windowStart.plusSeconds(55).format(TIME_FORMAT);

        JsonNode data = data(quality("/overview", admin, narrowStart, windowEndText));

        assertThat(data.path("totalCount").asLong()).isEqualTo(1L);
        assertThat(data.path("validCount").asLong()).isEqualTo(1L);
        assertThat(data.path("likeCount").asLong()).isZero();
        // 项目统一配置 spring.jackson.default-property-inclusion=non_null：
        // 比例为 null 时该字段"整体不输出"（等价于 null），前端按 undefined 渲染为 —
        JsonNode likeRate = data.path("likeRate");
        assertThat(likeRate.isNull() || likeRate.isMissingNode())
                .as("无反馈 → 点赞率不输出/为 null，且绝不能是 NaN").isTrue();
        assertThat(likeRate.asText()).isNotEqualTo("NaN");
    }

    @Test
    @DisplayName("TC-QI6：超过 90 天返回 10001")
    void oversizedRangeShouldBeRejected() throws Exception {
        String admin = login("admin", "123456");
        String start = LocalDateTime.now().minusDays(120).format(TIME_FORMAT);
        mockMvc.perform(quality("/overview", admin, start, windowEndText))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001));
    }

    // ==================================================================
    // 知识库管理员：数据权限
    // ==================================================================

    @Test
    @DisplayName("TC-QI7：知识库管理员只统计自己可读范围（看不到管理员私有库）")
    void managerShouldOnlySeeOwnScope() throws Exception {
        String manager = login(MANAGER_USERNAME, "123456");

        JsonNode overview = data(quality("/overview", manager, windowStartText, windowEndText));
        // 可读范围内只有自己那个库：h4/h5/h6 → 3 条，success 2 条，partial_fail 1 条；点赞 1
        assertThat(overview.path("totalCount").asLong()).isEqualTo(3L);
        assertThat(overview.path("validCount").asLong()).isEqualTo(2L);
        assertThat(overview.path("partialFailCount").asLong()).isEqualTo(1L);
        assertThat(overview.path("failCount").asLong()).isZero();
        assertThat(overview.path("likeCount").asLong()).isEqualTo(1L);
        assertThat(overview.path("dislikeCount").asLong()).isZero();
        assertThat(overview.path("likeRate").asDouble()).isEqualTo(1.0D);

        JsonNode rows = data(quality("/kb-stat", manager, windowStartText, windowEndText));
        assertThat(rows.size()).as("只应出现自己可读的知识库").isGreaterThanOrEqualTo(1);
        assertThat(findKb(rows, KB_ADMIN)).as("不得出现管理员私有库").isNull();
        JsonNode own = findKb(rows, KB_MANAGER);
        assertThat(own).isNotNull();
        assertThat(own.path("totalCount").asLong()).isEqualTo(3L);
    }

    // ==================================================================
    // 审计
    // ==================================================================

    @Test
    @DisplayName("TC-QI8：看板查询自动生成审计日志（含操作人）")
    void qualityQueryShouldWriteAuditLog() throws Exception {
        String admin = login("admin", "123456");
        data(quality("/overview", admin, windowStartText, windowEndText));

        long deadline = System.currentTimeMillis() + 40_000L;
        Integer count = 0;
        while (System.currentTimeMillis() < deadline) {
            count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(1) FROM sys_operation_audit_log "
                            + "WHERE action = 'RAG_QUALITY_OVERVIEW' AND module = 'RETRIEVAL' AND operator_id = ? "
                            + "AND operate_time >= ?",
                    Integer.class, adminId, windowStart);
            if (count != null && count > 0) {
                break;
            }
            Thread.sleep(200L);
        }
        assertThat(count).as("质量看板查询应写审计").isGreaterThan(0);
    }

    // ==================================================================
    // 测试辅助
    // ==================================================================

    /**
     * 构造看板查询请求。
     *
     * @param path      接口路径（如 /overview）
     * @param token     令牌
     * @param startTime 起始时间文本
     * @param endTime   结束时间文本
     * @return 请求构造器
     */
    private MockHttpServletRequestBuilder quality(String path, String token, String startTime, String endTime) {
        return get("/api/rag/quality" + path)
                .param("startTime", startTime)
                .param("endTime", endTime)
                .header("Authorization", "Bearer " + token);
    }

    /**
     * 在知识库统计结果中按ID查找一行。
     *
     * @param rows JSON 数组
     * @param kbId 知识库ID
     * @return 命中的节点；未找到返回 null
     */
    private JsonNode findKb(JsonNode rows, long kbId) {
        for (JsonNode node : rows) {
            if (node.path("kbId").asLong() == kbId) {
                return node;
            }
        }
        return null;
    }

    /**
     * 播种一条检索历史。
     *
     * @param seq        序号（用于拼ID）
     * @param kbIdsJson  知识库JSON数组
     * @param status     状态
     * @param elapsedMs  耗时
     * @param createTime 创建时间
     * @param query      查询文本
     */
    private void insertHistory(long seq, String kbIdsJson, String status, long elapsedMs,
                               LocalDateTime createTime, String query) {
        jdbcTemplate.update("INSERT INTO kb_rag_query_history (id, user_id, kb_ids, query_text, top_k, "
                        + "min_score, search_mode, elapsed_ms, status, chunk_count, chunk_summary, create_time) "
                        + "VALUES (?, ?, ?, ?, 5, 0.2, 'single', ?, ?, 2, "
                        + "'chunkId=1,docId=1,kbId=1,score=0.9', ?)",
                historyId(seq), adminId, kbIdsJson, query, elapsedMs, status, createTime);
    }

    /**
     * 播种一条反馈。
     *
     * @param seq         序号
     * @param historySeq  关联历史序号
     * @param type        类型
     * @param comment     评语
     */
    private void insertFeedback(long seq, long historySeq, String type, String comment) {
        jdbcTemplate.update("INSERT INTO kb_rag_query_feedback (id, query_history_id, user_id, feedback_type, "
                        + "feedback_comment, create_time, update_time) VALUES (?, ?, ?, ?, ?, ?, ?)",
                feedbackId(seq), historyId(historySeq), adminId, type, comment,
                windowStart.plusSeconds(1), windowStart.plusSeconds(1));
    }

    /**
     * 历史ID（固定高位区间，避免与雪花ID冲突）。
     *
     * @param seq 序号
     * @return ID
     */
    private long historyId(long seq) {
        return 7_310_000_000_000_000L + seq;
    }

    /**
     * 反馈ID。
     *
     * @param seq 序号
     * @return ID
     */
    private long feedbackId(long seq) {
        return 7_320_000_000_000_000L + seq;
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
     * 清理本用例播种的数据（反馈 → 历史 → 知识库 → 临时账号）。
     */
    private void clean() {
        jdbcTemplate.update("DELETE FROM kb_rag_query_feedback WHERE id >= ? AND id < ?",
                7_320_000_000_000_000L, 7_330_000_000_000_000L);
        jdbcTemplate.update("DELETE FROM kb_rag_query_history WHERE id >= ? AND id < ?",
                7_310_000_000_000_000L, 7_320_000_000_000_000L);
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id IN (?, ?)", KB_ADMIN, KB_MANAGER);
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
