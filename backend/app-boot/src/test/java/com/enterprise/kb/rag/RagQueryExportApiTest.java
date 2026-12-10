package com.enterprise.kb.rag;

import com.enterprise.kb.rag.export.RagExportMetadata;
import com.enterprise.kb.rag.export.RagExportStore;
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
import org.springframework.http.MediaType;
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
 * 【P3-15】检索历史分页 / CSV 导出 / 下载 的集成测试（真实 MySQL + Redis + MinIO）。
 *
 * <p><b>为什么要连真实中间件</b>：本功能的三个风险点都只在集成层暴露——
 * ①权限码只授给管理员，普通用户必须 20002；②导出文件真的写进了独立桶、下载拿得到字节；
 * ③元信息过期后必须给出 30022 而不是 30021。用 mock 验证不了这三条。</p>
 *
 * <p><b>数据隔离</b>：使用独立知识库 {@value #KB_SEED} 与独立主键区段播种，
 * 结束时按区段清理；导出桶用 {@code kb-rag-export-test}，不影响开发桶里的文件。
 * <b>每个查询都显式带 {@code kbIds} 收窄到该库</b>——管理员视角是全局的，
 * 同套件其它用例也会写入历史记录，只靠时间窗会让 total 随执行顺序漂移。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.storage.bucket=kb-documents-test",
        "kb.rag.cache.enabled=false",
        "kb.rag.parallel.enabled=false",
        "kb.rag.trace.enabled=false",
        "kb.rag.export.max-rows=50",
        "kb.rag.export.bucket=kb-rag-export-test",
        "kb.rag.export.retention-hours=72",
        "kb.rag.export.default-range-days=7"
})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("P3-15：检索历史分页 / 导出 / 下载（集成）")
@org.junit.jupiter.api.Tag("integration")
class RagQueryExportApiTest {

    /** 播种用知识库ID（独立于其它用例） */
    private static final long KB_SEED = 9983L;

    /** 历史ID区段起点 */
    private static final long HISTORY_BASE = 7_530_000_000_000_000L;

    /** 反馈ID区段起点 */
    private static final long FEEDBACK_BASE = 7_540_000_000_000_000L;

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private RagExportStore exportStore;

    private long adminId;
    private String startText;
    private String endText;

    /** 本用例生成的 exportId（结束前清理 Redis 元信息） */
    private final List<String> createdExports = new ArrayList<>();

    @BeforeAll
    void prepare() {
        clean();
        adminId = userId("admin");
        // 时间窗必须覆盖全部播种行（create_time 依次为 now-1/-2/-3 分钟），留足余量避免边界抖动
        LocalDateTime start = LocalDateTime.now().minusMinutes(30);
        startText = start.format(TIME_FORMAT);
        endText = start.plusHours(2).format(TIME_FORMAT);

        jdbcTemplate.update("INSERT INTO kb_knowledge_base (id, name, description, owner_id, visibility, status) "
                + "VALUES (?, 'P3-15导出用例库', 'P3-15', ?, 1, 1)", KB_SEED, adminId);
        // 管理员两条（其一慢查询 + 点踩），另一用户一条——用来验证"管理员可见全部"
        insertHistory(1L, adminId, "success", 120L, "P315正常样例");
        insertHistory(2L, adminId, "fail", 1500L, "P315慢查询样例");
        insertHistory(3L, 2L, "success", 200L, "P315他人样例");
        insertFeedback(2L, adminId, "dislike", "召回不相关");
    }

    @AfterAll
    void tearDown() {
        clean();
        createdExports.forEach(exportStore::remove);
    }

    @Test
    @DisplayName("TC-X1 管理员分页：可见全部记录，创建时间倒序，慢查询行标记 slowFlag")
    void adminPageShouldSeeAllRows() throws Exception {
        String token = login("admin", "123456");
        JsonNode data = data(get("/api/rag/query-export/page")
                .header("Authorization", "Bearer " + token)
                .param("startTime", startText).param("endTime", endText).param("kbIds", String.valueOf(KB_SEED))
                .param("current", "1").param("size", "10"));

        assertThat(data.path("total").asLong()).isEqualTo(3);
        JsonNode records = data.path("records");
        assertThat(records.size()).isEqualTo(3);
        // 播种 create_time 为 now-1/-2/-3 分钟，故倒序第一条是最新的"正常样例"
        assertThat(records.get(0).path("queryText").asText()).isEqualTo("P315正常样例");

        boolean sawSlow = false;
        for (JsonNode row : records) {
            if ("P315慢查询样例".equals(row.path("queryText").asText())) {
                assertThat(row.path("slowFlag").asBoolean()).isTrue();
                assertThat(row.path("slowThresholdMs").asLong()).isEqualTo(1000L);
                assertThat(row.path("feedbackType").asText()).isEqualTo("dislike");
                sawSlow = true;
            }
        }
        assertThat(sawSlow).as("1500ms 的那条必须被标记为慢查询").isTrue();
    }

    @Test
    @DisplayName("TC-X2 普通用户没有 monitor:view：20002（权限码只授管理员）")
    void viewerShouldBeForbidden() throws Exception {
        String token = login("viewer", "123456");
        mockMvc.perform(get("/api/rag/query-export/page").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20002));
    }

    @Test
    @DisplayName("TC-X3 反馈筛选：dislike 只命中点踩那条，并带出评语")
    void filterByFeedbackType() throws Exception {
        String token = login("admin", "123456");
        JsonNode data = data(get("/api/rag/query-export/page")
                .header("Authorization", "Bearer " + token)
                .param("startTime", startText).param("endTime", endText).param("kbIds", String.valueOf(KB_SEED))
                .param("feedbackType", "dislike"));

        assertThat(data.path("total").asLong()).isEqualTo(1);
        JsonNode row = data.path("records").get(0);
        assertThat(row.path("queryText").asText()).isEqualTo("P315慢查询样例");
        assertThat(row.path("feedbackComment").asText()).isEqualTo("召回不相关");
    }

    @Test
    @DisplayName("TC-X4 慢查询筛选：slowOnly=true 只命中 elapsed>阈值 的记录")
    void filterBySlowOnly() throws Exception {
        String token = login("admin", "123456");
        JsonNode data = data(get("/api/rag/query-export/page")
                .header("Authorization", "Bearer " + token)
                .param("startTime", startText).param("endTime", endText).param("kbIds", String.valueOf(KB_SEED))
                .param("slowOnly", "true"));

        assertThat(data.path("total").asLong()).isEqualTo(1);
        assertThat(data.path("records").get(0).path("elapsedMs").asLong()).isEqualTo(1500L);
    }

    @Test
    @DisplayName("TC-X5 导出下载闭环：生成 exportId → 下载得到带 BOM 的 CSV（用户ID已掩码）")
    void exportAndDownloadRoundTrip() throws Exception {
        String token = login("admin", "123456");
        JsonNode task = data(post("/api/rag/query-export/export")
                .header("Authorization", "Bearer " + token)
                .param("startTime", startText).param("endTime", endText).param("kbIds", String.valueOf(KB_SEED)));
        String exportId = task.path("exportId").asText();
        createdExports.add(exportId);

        assertThat(exportId).hasSize(32);
        assertThat(task.path("rowCount").asInt()).isEqualTo(3);
        assertThat(task.path("fileName").asText()).startsWith("rag-query-history-").endsWith(".csv");
        assertThat(task.path("downloadUrl").asText())
                .isEqualTo("/api/rag/query-export/" + exportId + "/download");
        assertThat(task.path("expiresAt").asText()).isNotBlank();
        assertThat(task.toString()).doesNotContain("kb-rag-export-test");

        MvcResult result = mockMvc.perform(get("/api/rag/query-export/" + exportId + "/download")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(result.getResponse().getContentType()).contains("text/csv");
        assertThat(result.getResponse().getHeader("Content-Disposition")).contains("attachment");

        String csv = new String(result.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
        assertThat(csv).startsWith("\uFEFF查询时间,用户,查询文本");
        assertThat(csv).contains("P315慢查询样例").contains("dislike").contains("召回不相关");
        assertThat(csv).doesNotContain("doc=").as("导出件不得包含切片内部信息");
        assertThat(csv).contains("***").as("用户ID必须掩码");
    }

    @Test
    @DisplayName("TC-X6 下载不存在的 exportId：30021")
    void downloadUnknownExport() throws Exception {
        String token = login("admin", "123456");
        mockMvc.perform(get("/api/rag/query-export/not-exists-export/download")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(30021));
    }

    @Test
    @DisplayName("TC-X7 元信息已过期：30022（宽限期内仍能区分「过期」与「不存在」）")
    void downloadExpiredExport() throws Exception {
        String token = login("admin", "123456");
        JsonNode task = data(post("/api/rag/query-export/export")
                .header("Authorization", "Bearer " + token)
                .param("startTime", startText).param("endTime", endText).param("kbIds", String.valueOf(KB_SEED)));
        String exportId = task.path("exportId").asText();
        createdExports.add(exportId);

        RagExportMetadata metadata = exportStore.find(exportId).orElseThrow();
        metadata.setExpiresAt(LocalDateTime.now().minusMinutes(1));
        exportStore.save(metadata, java.time.Duration.ofMinutes(10));

        mockMvc.perform(get("/api/rag/query-export/" + exportId + "/download")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(30022));
    }

    @Test
    @DisplayName("TC-X8 时间跨度超过 90 天：10001")
    void rejectTooWideRange() throws Exception {
        String token = login("admin", "123456");
        mockMvc.perform(get("/api/rag/query-export/page")
                        .header("Authorization", "Bearer " + token)
                        .param("startTime", LocalDateTime.now().minusDays(120).format(TIME_FORMAT))
                        .param("endTime", LocalDateTime.now().format(TIME_FORMAT)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001));
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    /**
     * 播种一条检索历史（create_time 依次递减，保证倒序稳定）。
     *
     * @param seq       序号
     * @param userId    用户ID
     * @param status    状态
     * @param elapsedMs 耗时
     * @param query     查询文本
     */
    private void insertHistory(long seq, long userId, String status, long elapsedMs, String query) {
        jdbcTemplate.update("INSERT INTO kb_rag_query_history (id, user_id, kb_ids, query_text, top_k, min_score, "
                        + "search_mode, elapsed_ms, status, chunk_count, chunk_summary, create_time) "
                        + "VALUES (?, ?, ?, ?, 5, 0.5, 'single', ?, ?, 2, 'doc=1;chunk=2;score=0.9', ?)",
                HISTORY_BASE + seq, userId, "[" + KB_SEED + "]", query, elapsedMs, status,
                LocalDateTime.now().minusMinutes(seq).withNano(0));
    }

    /**
     * 播种一条反馈。
     *
     * @param historySeq 历史序号
     * @param userId     用户ID
     * @param type       反馈类型
     * @param comment    评语
     */
    private void insertFeedback(long historySeq, long userId, String type, String comment) {
        jdbcTemplate.update("INSERT INTO kb_rag_query_feedback (id, query_history_id, user_id, feedback_type, "
                        + "feedback_comment, create_time, update_time) VALUES (?, ?, ?, ?, ?, NOW(), NOW())",
                FEEDBACK_BASE + historySeq, HISTORY_BASE + historySeq, userId, type, comment);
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
                FEEDBACK_BASE, FEEDBACK_BASE + 1000L);
        jdbcTemplate.update("DELETE FROM kb_rag_query_history WHERE id >= ? AND id < ?",
                HISTORY_BASE, HISTORY_BASE + 1000L);
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id = ?", KB_SEED);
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
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data").path("token").asText();
    }
}
