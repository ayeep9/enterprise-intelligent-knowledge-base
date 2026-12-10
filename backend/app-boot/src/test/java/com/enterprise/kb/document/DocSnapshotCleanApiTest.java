package com.enterprise.kb.document;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.service.DocSnapshotService;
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
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P2-22】文档快照清理接口验收测试（真实数据库 + 真实调度线程池）。
 *
 * <p>用合成文档ID写入快照 fixture，构造四种形态：</p>
 * <ul>
 *     <li>{@code DOC_OVER}：5 条未过期快照（上限 3）→ 只应保留最新 3 条；</li>
 *     <li>{@code DOC_EXPIRED}：3 条全部过期 → 删 2 条，<b>最新一条必须保留</b>；</li>
 *     <li>{@code DOC_ONLY_LATEST}：只有 1 条且已过期 → <b>必须保留</b>（它就是最新一条）；</li>
 *     <li>{@code DOC_AT_LIMIT}：正好 3 条（等于上限）→ 定时清理不动它，
 *         但"写入新快照前"会先裁掉最早一条，保证总量不超上限。</li>
 * </ul>
 *
 * <p>本类通过 {@code properties} 把上限压到 3、保留天数压到 30，使用例不依赖默认配置。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.doc.snapshot.max-count-per-doc=3",
        "kb.doc.snapshot.retain-days=30",
        "kb.doc.snapshot.batch-size=2",
        "kb.doc.snapshot.batch-sleep-ms=0"
})
@AutoConfigureMockMvc
@DisplayName("P2-22：文档快照清理接口")
@org.junit.jupiter.api.Tag("integration")
class DocSnapshotCleanApiTest {

    /** fixture 文档ID基址（远离真实雪花ID，便于识别与清理） */
    private static final long DOC_OVER = 999_100_000_000_000_001L;

    private static final long DOC_EXPIRED = 999_100_000_000_000_002L;

    private static final long DOC_ONLY_LATEST = 999_100_000_000_000_003L;

    private static final long DOC_AT_LIMIT = 999_100_000_000_000_004L;

    private static final long FIXTURE_BASE = 999_100_000_000_000_000L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DocSnapshotService docSnapshotService;

    @BeforeEach
    void prepareFixture() {
        cleanFixture();
        // ① 5 条未过期快照：超出上限 3 → 期望保留 v3/v4/v5
        LocalDateTime now = LocalDateTime.now();
        for (int version = 1; version <= 5; version++) {
            insertSnapshot(DOC_OVER, version, now.minusMinutes(10L - version));
        }
        // ② 3 条全部过期 → 期望只保留最新 v3
        LocalDateTime expired = now.minusDays(100);
        for (int version = 1; version <= 3; version++) {
            insertSnapshot(DOC_EXPIRED, version, expired.minusMinutes(10L - version));
        }
        // ③ 只有 1 条且过期 → 必须保留
        insertSnapshot(DOC_ONLY_LATEST, 1, now.minusDays(200));
        // ④ 正好等于上限
        for (int version = 1; version <= 3; version++) {
            insertSnapshot(DOC_AT_LIMIT, version, now.minusMinutes(10L - version));
        }
    }

    @AfterEach
    void cleanFixture() {
        jdbcTemplate.update("DELETE FROM kb_doc_snapshot WHERE doc_id BETWEEN ? AND ?",
                FIXTURE_BASE, FIXTURE_BASE + 99);
        // 文档 / 切片 fixture 同样要清理：否则会串到下一个用例（例如"清理不触碰文档"的断言）
        jdbcTemplate.update("DELETE FROM kb_chunk WHERE doc_id BETWEEN ? AND ?", FIXTURE_BASE, FIXTURE_BASE + 99);
        jdbcTemplate.update("DELETE FROM kb_document WHERE id BETWEEN ? AND ?", FIXTURE_BASE, FIXTURE_BASE + 99);
    }

    // ==================================================================
    // TC-I1：手动清理 + 进度查询
    // ==================================================================

    @Test
    @DisplayName("TC-I1：手动清理异步执行，进度可查；超限保留最新 N 条、过期记录被清理")
    void shouldCleanManuallyAndReportProgress() throws Exception {
        String admin = login("admin", "123456");

        JsonNode task = data(post("/api/doc/snapshot/clean/manual")
                .header("Authorization", "Bearer " + admin));
        String taskId = task.path("taskId").asText();
        assertThat(taskId).isNotBlank();
        assertThat(task.path("trigger").asText()).isEqualTo("MANUAL");
        assertThat(task.path("retainDays").asInt()).as("生效配置来自 yml/属性").isEqualTo(30);
        assertThat(task.path("maxCountPerDoc").asInt()).isEqualTo(3);

        JsonNode finished = pollUntilDone(admin, taskId);
        assertThat(finished.path("status").asText()).isEqualTo("COMPLETED");
        assertThat(finished.path("deletedExpired").asInt()).as("DOC_EXPIRED 过期 2 条").isEqualTo(2);
        assertThat(finished.path("deletedOverLimit").asInt()).as("DOC_OVER 超限 2 条").isEqualTo(2);
        assertThat(finished.path("deletedTotal").asInt()).isEqualTo(finished.path("candidateTotal").asInt());
        assertThat(finished.path("candidateTotal").asInt()).isGreaterThanOrEqualTo(4);

        // 超限：只保留最新 3 条
        assertThat(versions(DOC_OVER)).containsExactly(3, 4, 5);
        // 过期：删掉两条旧的，最新一条保留
        assertThat(versions(DOC_EXPIRED)).containsExactly(3);
        // 只有最新一条：无论多旧都保留
        assertThat(versions(DOC_ONLY_LATEST)).containsExactly(1);
        // 正好等于上限：本次清理不动它
        assertThat(versions(DOC_AT_LIMIT)).containsExactly(1, 2, 3);
        // 当前生效文档与切片完全不受影响
        assertThat(tableCount("kb_document", DOC_OVER)).isZero();
    }

    @Test
    @DisplayName("TC-I1：清理不触碰 kb_document / kb_chunk（只删快照行）")
    void shouldNotTouchDocumentOrChunk() throws Exception {
        // 为 DOC_OVER 造一条真实文档与切片，清理后必须仍在
        insertDocument(DOC_OVER);
        insertChunk(DOC_OVER);
        String admin = login("admin", "123456");
        String taskId = data(post("/api/doc/snapshot/clean/manual")
                .header("Authorization", "Bearer " + admin)).path("taskId").asText();
        pollUntilDone(admin, taskId);

        assertThat(tableCount("kb_document", DOC_OVER)).as("文档行必须保留").isEqualTo(1);
        assertThat(tableCount("kb_chunk", DOC_OVER)).as("切片行必须保留").isEqualTo(1);
    }

    // ==================================================================
    // TC-I2：写入前的数量上限裁剪
    // ==================================================================

    @Test
    @DisplayName("TC-I2：快照数已达上限时，写入新快照前先删最早一条（保留最新一条）")
    void shouldTrimOldestBeforeInsert() {
        KbDocument document = new KbDocument();
        document.setId(DOC_AT_LIMIT);
        document.setKbId(1L);
        document.setFileName("上限裁剪.txt");

        docSnapshotService.createSnapshot(document, "写入前裁剪");

        assertThat(versions(DOC_AT_LIMIT))
                .as("写入 v4 后总量仍为上限 3，最早一条被裁掉")
                .containsExactly(2, 3, 4);
    }

    // ==================================================================
    // TC-I3：配置与任务查询
    // ==================================================================

    @Test
    @DisplayName("TC-I3：配置接口返回保留天数 / 单文档上限 / 规则说明")
    void shouldReturnConfig() throws Exception {
        String admin = login("admin", "123456");

        JsonNode config = data(get("/api/doc/snapshot/clean/config")
                .header("Authorization", "Bearer " + admin));

        assertThat(config.path("retainDays").asInt()).isEqualTo(30);
        assertThat(config.path("maxCountPerDoc").asInt()).isEqualTo(3);
        assertThat(config.path("rule").asText()).contains("最新的一条快照永不删除");
        assertThat(config.path("enabled").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("TC-I3：taskId 不存在 → 30015")
    void shouldReportTaskNotFound() throws Exception {
        String admin = login("admin", "123456");

        mockMvc.perform(get("/api/doc/snapshot/clean/status/not-exist-task")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(30015));
    }

    // ==================================================================
    // TC-I4：审计日志
    // ==================================================================

    @Test
    @DisplayName("TC-I4：清理过程写审计（触发方式、清理条数、结果），手动触发能记到操作人")
    void shouldWriteAuditLog() throws Exception {
        String admin = login("admin", "123456");
        String taskId = data(post("/api/doc/snapshot/clean/manual")
                .header("Authorization", "Bearer " + admin)).path("taskId").asText();
        JsonNode finished = pollUntilDone(admin, taskId);
        int deletedTotal = finished.path("deletedTotal").asInt();

        List<java.util.Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT module, action, result, before_snapshot, after_snapshot, operator_id "
                        + "FROM sys_operation_audit_log WHERE action = 'SNAPSHOT_CLEAN' "
                        + "ORDER BY operate_time DESC LIMIT 1");

        assertThat(rows).as("必须留下清理审计记录").isNotEmpty();
        java.util.Map<String, Object> audit = rows.get(0);
        assertThat(audit.get("module")).isEqualTo("DOCUMENT");
        assertThat(audit.get("result")).isEqualTo("SUCCESS");
        assertThat(String.valueOf(audit.get("before_snapshot"))).contains("MANUAL").contains("taskId");
        assertThat(String.valueOf(audit.get("after_snapshot")))
                .contains("\"deletedTotal\":" + deletedTotal)
                .contains("COMPLETED");
        assertThat(((Number) audit.get("operator_id")).longValue())
                .as("手动触发经上下文传递装饰器后应记录真实操作人")
                .isEqualTo(1L);
    }

    // ==================================================================
    // TC-I5：权限
    // ==================================================================

    @Test
    @DisplayName("TC-I5：权限码 doc:snapshot:clean —— 只读账号三个接口均 20002")
    void shouldRespectPermission() throws Exception {
        String viewer = login("viewer", "123456");

        mockMvc.perform(get("/api/doc/snapshot/clean/config")
                        .header("Authorization", "Bearer " + viewer))
                .andExpect(jsonPath("$.code").value(20002));
        mockMvc.perform(post("/api/doc/snapshot/clean/manual")
                        .header("Authorization", "Bearer " + viewer))
                .andExpect(jsonPath("$.code").value(20002));
        mockMvc.perform(get("/api/doc/snapshot/clean/status/any-task")
                        .header("Authorization", "Bearer " + viewer))
                .andExpect(jsonPath("$.code").value(20002));
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    /**
     * 轮询任务直到结束（最多 20 秒）。
     *
     * @param token  令牌
     * @param taskId 任务ID
     * @return 完成后的任务
     * @throws Exception 请求异常
     */
    private JsonNode pollUntilDone(String token, String taskId) throws Exception {
        JsonNode task = null;
        for (int i = 0; i < 100; i++) {
            task = data(get("/api/doc/snapshot/clean/status/" + taskId)
                    .header("Authorization", "Bearer " + token));
            if (!"RUNNING".equals(task.path("status").asText())) {
                return task;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("清理任务超时未结束：" + task);
    }

    /**
     * 取某文档剩余快照的版本号（升序）。
     *
     * @param docId 文档ID
     * @return 版本号列表
     */
    private List<Integer> versions(long docId) {
        return jdbcTemplate.queryForList(
                "SELECT version FROM kb_doc_snapshot WHERE doc_id = ? ORDER BY version",
                Integer.class, docId);
    }

    /**
     * 统计某表指定文档的行数。
     *
     * @param table 表名
     * @param docId 文档ID列的值（kb_document 用 id，kb_chunk 用 doc_id）
     * @return 行数
     */
    private int tableCount(String table, long docId) {
        String column = "kb_document".equals(table) ? "id" : "doc_id";
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM " + table + " WHERE " + column + " = ?", Integer.class, docId);
        return count == null ? 0 : count;
    }

    /**
     * 插入快照 fixture。
     *
     * @param docId      文档ID
     * @param version    版本号
     * @param createTime 创建时间
     */
    private void insertSnapshot(long docId, int version, LocalDateTime createTime) {
        jdbcTemplate.update("INSERT INTO kb_doc_snapshot "
                        + "(id, doc_id, kb_id, version, doc_title, doc_content, chunk_count, "
                        + "create_by, create_time, remark) VALUES (?, ?, 1, ?, ?, ?, 1, 'fixture', ?, ?)",
                docId * 100 + version, docId, version, "fixture-v" + version,
                "第 " + version + " 版正文", createTime, "fixture");
    }

    /**
     * 插入文档 fixture（用于验证"清理不触碰文档"）。
     *
     * @param docId 文档ID
     */
    private void insertDocument(long docId) {
        jdbcTemplate.update("INSERT INTO kb_document "
                        + "(id, kb_id, file_name, file_ext, content_type, file_size, file_md5, bucket, object_key, "
                        + "status, chunk_count, uploader_id, create_time, update_time, create_by, deleted) "
                        + "VALUES (?, 1, 'p222-fixture.txt', 'txt', 'text/plain', 32, ?, 'kb-documents', ?, "
                        + "2, 1, 1, ?, ?, 1, 0)",
                docId, String.format("%032x", docId), "1/p222-" + docId + ".txt",
                LocalDateTime.now(), LocalDateTime.now());
    }

    /**
     * 插入切片 fixture。
     *
     * @param docId 文档ID
     */
    private void insertChunk(long docId) {
        jdbcTemplate.update("INSERT INTO kb_chunk "
                        + "(id, doc_id, kb_id, chunk_index, content, content_length, char_start, char_end, "
                        + "token_count, vector_status, create_time, update_time) "
                        + "VALUES (?, ?, 1, 0, 'fixture 正文', 10, 0, 10, 5, 1, ?, ?)",
                docId * 10, docId, LocalDateTime.now(), LocalDateTime.now());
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
