package com.enterprise.kb.document;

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
 * 【P2-25】快照版本对比接口验收测试（真实数据库）。
 *
 * <p>覆盖：diff 结构与三种标记、跨文档 30003、快照不存在 30014、超长截断（把
 * {@code kb.doc.snapshot.compare.max-length} 压到 200）、权限 20002 与对比审计。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.doc.snapshot.compare.max-length=200"
})
@AutoConfigureMockMvc
@DisplayName("P2-25：文档快照版本对比接口")
@org.junit.jupiter.api.Tag("integration")
class DocSnapshotCompareApiTest {

    /** 演示知识库（admin 为 owner） */
    private static final long KB_ID = 1L;

    /** 主 fixture 文档 */
    private static final long DOC_ID = 997_300_000_000_000_001L;

    /** 另一个文档（用于跨文档校验） */
    private static final long OTHER_DOC_ID = 997_300_000_000_000_002L;

    private static final long FIXTURE_BASE = 997_300_000_000_000_000L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void prepareFixture() {
        cleanFixture();
        insertDocument(DOC_ID);
        insertDocument(OTHER_DOC_ID);
        insertSnapshot(1, DOC_ID, 1, "第一段：年假提前三个工作日申请。\n第二段：报销次月十日前提交。", "更新标题");
        insertSnapshot(2, DOC_ID, 2, "第一段：年假提前三个工作日申请。\n第二段：报销次月十五日前提交。\n第三段：新增条款。",
                "更新内容");
        insertSnapshot(1, OTHER_DOC_ID, 1, "另一个文档的正文", "初始");
    }

    @AfterEach
    void cleanFixture() {
        jdbcTemplate.update("DELETE FROM kb_doc_snapshot WHERE doc_id BETWEEN ? AND ?", FIXTURE_BASE, FIXTURE_BASE + 99);
        jdbcTemplate.update("DELETE FROM kb_document WHERE id BETWEEN ? AND ?", FIXTURE_BASE, FIXTURE_BASE + 99);
    }

    // ==================================================================
    // TC-X1：正常对比
    // ==================================================================

    @Test
    @DisplayName("TC-X1：同文档两版本对比返回 diff 结构（左右元信息 + added/removed/unchanged 分段 + 统计）")
    void shouldCompareTwoVersions() throws Exception {
        String admin = login("admin", "123456");

        JsonNode data = data(get("/api/doc/snapshot/compare")
                .header("Authorization", "Bearer " + admin)
                .param("docId", String.valueOf(DOC_ID))
                .param("leftSnapshotId", String.valueOf(snapshotId(1, DOC_ID)))
                .param("rightSnapshotId", String.valueOf(snapshotId(2, DOC_ID))));

        assertThat(data.path("docId").asLong()).isEqualTo(DOC_ID);
        assertThat(data.path("kbId").asLong()).isEqualTo(KB_ID);
        assertThat(data.path("left").path("version").asInt()).isEqualTo(1);
        assertThat(data.path("right").path("version").asInt()).isEqualTo(2);
        assertThat(data.path("left").path("createBy").asText()).isEqualTo("admin");
        assertThat(data.path("left").path("chunkCount").asInt()).isEqualTo(2);
        assertThat(data.path("truncated").asBoolean()).isFalse();
        assertThat(data.path("totalChars").asInt()).isGreaterThan(0);

        List<String> types = new ArrayList<>();
        JsonNode segments = data.path("segments");
        List<String> unchanged = new ArrayList<>();
        List<String> added = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        for (JsonNode segment : segments) {
            String type = segment.path("type").asText();
            types.add(type);
            if ("unchanged".equals(type)) {
                unchanged.add(segment.path("text").asText());
            } else if ("added".equals(type)) {
                added.add(segment.path("text").asText());
            } else if ("removed".equals(type)) {
                removed.add(segment.path("text").asText());
            }
        }

        assertThat(types).as("只允许三种标记").allMatch(type -> List.of("added", "removed", "unchanged").contains(type));
        assertThat(unchanged).as("第一段两边一致").anyMatch(text -> text.contains("年假提前三个工作日申请"));
        assertThat(removed).as("被改写的旧段落应标记 removed").anyMatch(text -> text.contains("次月十日前提交"));
        assertThat(added).as("新增段落应标记 added").anyMatch(text -> text.contains("次月十五日前提交"));
        assertThat(added).as("新增段落应标记 added").anyMatch(text -> text.contains("第三段：新增条款"));
        assertThat(data.path("addedCount").asInt()).isEqualTo(added.size());
        assertThat(data.path("removedCount").asInt()).isEqualTo(removed.size());
        assertThat(data.path("unchangedCount").asInt()).isEqualTo(unchanged.size());
    }

    @Test
    @DisplayName("TC-X2：超长正文按 max-length=200 截断，返回 truncated=true 与「改用导出」提示")
    void shouldTruncateLongContent() throws Exception {
        String admin = login("admin", "123456");
        insertSnapshot(4, DOC_ID, 9, "很长的段落。".repeat(100), "超长版本");
        insertSnapshot(5, DOC_ID, 10, "另一份很长的段落。".repeat(100), "超长版本2");

        JsonNode data = data(get("/api/doc/snapshot/compare")
                .header("Authorization", "Bearer " + admin)
                .param("docId", String.valueOf(DOC_ID))
                .param("leftSnapshotId", String.valueOf(snapshotId(4, DOC_ID)))
                .param("rightSnapshotId", String.valueOf(snapshotId(5, DOC_ID))));

        assertThat(data.path("truncated").asBoolean()).isTrue();
        assertThat(data.path("left").path("truncated").asBoolean()).isTrue();
        assertThat(data.path("left").path("charCount").asInt()).isEqualTo(200);
        assertThat(data.path("left").path("originalCharCount").asInt()).isEqualTo(600);
        assertThat(data.path("message").asText()).contains("内容已截断").contains("导出");
        assertThat(data.path("totalChars").asInt()).isEqualTo(400);
    }

    // ==================================================================
    // TC-X3：校验
    // ==================================================================

    @Test
    @DisplayName("TC-X3：跨文档对比 → 30003；快照不存在 → 30014；同一快照 → 10001")
    void shouldRejectInvalidPairs() throws Exception {
        String admin = login("admin", "123456");

        mockMvc.perform(get("/api/doc/snapshot/compare")
                        .header("Authorization", "Bearer " + admin)
                        .param("docId", String.valueOf(DOC_ID))
                        .param("leftSnapshotId", String.valueOf(snapshotId(1, DOC_ID)))
                        .param("rightSnapshotId", String.valueOf(snapshotId(1, OTHER_DOC_ID))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(30003));

        mockMvc.perform(get("/api/doc/snapshot/compare")
                        .header("Authorization", "Bearer " + admin)
                        .param("docId", String.valueOf(DOC_ID))
                        .param("leftSnapshotId", String.valueOf(snapshotId(1, DOC_ID)))
                        .param("rightSnapshotId", "997300000000009998"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(30014));

        mockMvc.perform(get("/api/doc/snapshot/compare")
                        .header("Authorization", "Bearer " + admin)
                        .param("docId", String.valueOf(DOC_ID))
                        .param("leftSnapshotId", String.valueOf(snapshotId(1, DOC_ID)))
                        .param("rightSnapshotId", String.valueOf(snapshotId(1, DOC_ID))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001));
    }

    @Test
    @DisplayName("TC-X4：无 doc:snapshot:list 权限 → 20002")
    void shouldRespectPermission() throws Exception {
        String viewer = login("viewer", "123456");

        mockMvc.perform(get("/api/doc/snapshot/compare")
                        .header("Authorization", "Bearer " + viewer)
                        .param("docId", String.valueOf(DOC_ID))
                        .param("leftSnapshotId", String.valueOf(snapshotId(1, DOC_ID)))
                        .param("rightSnapshotId", String.valueOf(snapshotId(2, DOC_ID))))
                .andExpect(jsonPath("$.code").value(20002));
    }

    // ==================================================================
    // TC-X5：审计
    // ==================================================================

    @Test
    @DisplayName("TC-X5：对比写 SNAPSHOT_COMPARE 审计（含两个快照ID与文档ID）")
    void shouldWriteCompareAudit() throws Exception {
        String admin = login("admin", "123456");

        data(get("/api/doc/snapshot/compare")
                .header("Authorization", "Bearer " + admin)
                .param("docId", String.valueOf(DOC_ID))
                .param("leftSnapshotId", String.valueOf(snapshotId(1, DOC_ID)))
                .param("rightSnapshotId", String.valueOf(snapshotId(2, DOC_ID))));

        // 审计是异步线程写的，且同一测试类内多个用例共用同一个 docId，
        // 因此这里按"两个快照ID"精确轮询本条审计，而不是取最新一条（否则会读到别的用例的审计）。
        String leftId = String.valueOf(snapshotId(1, DOC_ID));
        String rightId = String.valueOf(snapshotId(2, DOC_ID));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < 40 && rows.isEmpty(); i++) {
            rows = jdbcTemplate.queryForList(
                    "SELECT action, module, result, kb_id, doc_id, after_snapshot FROM sys_operation_audit_log "
                            + "WHERE action = 'SNAPSHOT_COMPARE' AND doc_id = ? "
                            + "AND after_snapshot LIKE ? AND after_snapshot LIKE ? ORDER BY id DESC LIMIT 1",
                    DOC_ID, "%\"leftSnapshotId\":\"" + leftId + "\"%", "%\"rightSnapshotId\":\"" + rightId + "\"%");
            if (rows.isEmpty()) {
                Thread.sleep(150);
            }
        }

        assertThat(rows).as("对比审计应在数秒内落库").hasSize(1);
        Map<String, Object> row = rows.get(0);
        assertThat(row.get("module")).isEqualTo("DOCUMENT");
        assertThat(row.get("result")).isEqualTo("SUCCESS");
        assertThat(((Number) row.get("kb_id")).longValue()).isEqualTo(KB_ID);
        assertThat(String.valueOf(row.get("after_snapshot")))
                .contains("\"leftSnapshotId\":\"" + snapshotId(1, DOC_ID) + "\"")
                .contains("\"rightSnapshotId\":\"" + snapshotId(2, DOC_ID) + "\"")
                .contains("\"leftVersion\":1")
                .contains("\"rightVersion\":2");
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    /**
     * 计算 fixture 快照ID。
     *
     * <p>注意：fixture 的文档ID本身是 1e18 量级（贴近雪花ID上限），
     * 因此这里<b>不能</b>用 {@code docId * 100 + version}——会溢出成负数并让"插入"与"查询"算出不同的值。
     * 改为在 fixture 基址上加小偏移（按文档分槽），既唯一又不会溢出。</p>
     *
     * @param version 版本号（槽内序号）
     * @param docId   文档ID
     * @return 快照ID
     */
    private long snapshotId(int version, long docId) {
        return FIXTURE_BASE + (docId - FIXTURE_BASE) * 100 + version;
    }

    /**
     * 插入文档 fixture。
     *
     * @param docId 文档ID
     */
    private void insertDocument(long docId) {
        jdbcTemplate.update("INSERT INTO kb_document "
                        + "(id, kb_id, file_name, file_ext, content_type, file_size, file_md5, bucket, object_key, "
                        + "status, chunk_count, uploader_id, create_time, update_time, create_by, deleted) "
                        + "VALUES (?, ?, ?, 'txt', 'text/plain', 32, ?, 'kb-documents', ?, 2, 2, 1, ?, ?, 1, 0)",
                docId, KB_ID, "p225-" + docId + ".txt", String.format("%032x", docId),
                "1/p225-" + docId + ".txt", LocalDateTime.now(), LocalDateTime.now());
    }

    /**
     * 插入快照 fixture。
     *
     * @param version   版本号
     * @param docId     文档ID
     * @param content   正文
     * @param remark    备注
     */
    private void insertSnapshot(int version, long docId, int displayVersion, String content, String remark) {
        jdbcTemplate.update("INSERT INTO kb_doc_snapshot "
                        + "(id, doc_id, kb_id, version, doc_title, doc_content, chunk_count, "
                        + "create_by, create_time, remark) VALUES (?, ?, ?, ?, ?, ?, 2, 'admin', ?, ?)",
                snapshotId(version, docId), docId, KB_ID, displayVersion, "p225-fixture.txt",
                content, LocalDateTime.now(), remark);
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
