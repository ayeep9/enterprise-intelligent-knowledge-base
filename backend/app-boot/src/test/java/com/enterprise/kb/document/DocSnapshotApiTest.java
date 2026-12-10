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

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P2-21】文档历史版本快照接口验收测试。
 *
 * <p>覆盖：<b>更新触发快照（标题 / 内容）</b>、<b>列表分页与摘要</b>、<b>详情</b>、
 * <b>回滚（含"回滚再生成新版本"与幂等重放）</b>、<b>各类校验与异常码</b>、<b>权限沿用既有 RBAC</b>。</p>
 *
 * <p>fixture 直接写入 {@code kb_document}/{@code kb_chunk}（文档ID用 998 开头的合成雪花ID），
 * 避免依赖 MinIO 上传链路；用例结束统一清理，不污染演示数据。
 * 知识库用 id=1（admin 是其 owner 且有 ADMIN 成员权限），从而与既有的知识库成员权限校验口径一致。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest
@AutoConfigureMockMvc
@DisplayName("P2-21：文档历史版本快照接口")
@org.junit.jupiter.api.Tag("integration")
class DocSnapshotApiTest {

    /** 演示知识库（admin 为 owner） */
    private static final long KB_ID = 1L;

    /** fixture 文档ID */
    private static final long DOC_ID = 998_000_000_000_000_001L;

    /** 不存在的文档ID */
    private static final long MISSING_DOC_ID = 998_000_000_000_009_999L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void prepareFixture() {
        cleanFixture();
        jdbcTemplate.update("INSERT INTO kb_document "
                        + "(id, kb_id, file_name, file_ext, content_type, file_size, file_md5, bucket, object_key, "
                        + "status, chunk_count, uploader_id, create_time, update_time, create_by, deleted) "
                        + "VALUES (?, ?, '制度手册.txt', 'txt', 'text/plain', 128, ?, 'kb-documents', ?, "
                        + "2, 2, 1, ?, ?, 1, 0)",
                DOC_ID, KB_ID, String.format("%032x", DOC_ID), "1/" + DOC_ID + ".txt",
                LocalDateTime.now(), LocalDateTime.now());
        insertChunk(0, "第一段：年假需提前三个工作日申请。");
        insertChunk(1, "第二段：病假需提供医院证明。");
    }

    @AfterEach
    void cleanFixture() {
        jdbcTemplate.update("DELETE FROM kb_doc_snapshot WHERE doc_id BETWEEN ? AND ?",
                DOC_ID, DOC_ID + 99);
        jdbcTemplate.update("DELETE FROM kb_chunk WHERE doc_id BETWEEN ? AND ?", DOC_ID, DOC_ID + 99);
        jdbcTemplate.update("DELETE FROM kb_document WHERE id BETWEEN ? AND ?", DOC_ID, DOC_ID + 99);
    }

    // ==================================================================
    // TC-A1：更新触发快照
    // ==================================================================

    @Test
    @DisplayName("TC-A1：改标题后生成 v1 快照（标题已更新，正文为当前切片拼接）")
    void shouldCreateSnapshotAfterRename() throws Exception {
        String admin = login("admin", "123456");

        mockMvc.perform(patch("/api/documents/" + DOC_ID)
                        .header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileName\":\"制度手册-2026版.txt\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.fileName").value("制度手册-2026版.txt"));

        assertThat(countSnapshots()).isEqualTo(1);
        assertThat(column("version", "doc_title")).isEqualTo("1|制度手册-2026版.txt");
        assertThat(column("doc_content", null))
                .isEqualTo("第一段：年假需提前三个工作日申请。\n第二段：病假需提供医院证明。");
        assertThat(column("create_by", "chunk_count")).isEqualTo("admin|2");
        assertThat(column("remark", null)).isEqualTo("更新标题");
    }

    @Test
    @DisplayName("TC-A2：改内容后切片被替换为单切片、chunk_count 同步，并生成 v2")
    void shouldCreateSnapshotAfterContentUpdate() throws Exception {
        String admin = login("admin", "123456");
        updateTitle(admin, "制度手册.txt");

        mockMvc.perform(patch("/api/documents/" + DOC_ID)
                        .header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"全新正文\",\"remark\":\"改版\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.chunkCount").value(1));

        Integer chunkRows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM kb_chunk WHERE doc_id = ?", Integer.class, DOC_ID);
        assertThat(chunkRows).as("正文更新后只保留一条切片").isEqualTo(1);
        String chunkContent = jdbcTemplate.queryForObject(
                "SELECT content FROM kb_chunk WHERE doc_id = ?", String.class, DOC_ID);
        assertThat(chunkContent).isEqualTo("全新正文");
        Integer vectorStatus = jdbcTemplate.queryForObject(
                "SELECT vector_status FROM kb_chunk WHERE doc_id = ?", Integer.class, DOC_ID);
        assertThat(vectorStatus).as("替换正文必须回到待向量化").isZero();

        assertThat(countSnapshots()).isEqualTo(2);
        assertThat(columnWhereVersion("doc_content", 2)).isEqualTo("全新正文");
        assertThat(columnWhereVersion("chunk_count", 2)).isEqualTo("1");
        assertThat(columnWhereVersion("remark", 2)).isEqualTo("改版");
        assertThat(columnWhereVersion("doc_title", 2)).isEqualTo("制度手册.txt");
    }

    @Test
    @DisplayName("TC-A3：标题与内容都不传 → 参数校验失败（10001），不产生快照")
    void shouldRejectEmptyUpdate() throws Exception {
        String admin = login("admin", "123456");

        mockMvc.perform(patch("/api/documents/" + DOC_ID)
                        .header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001));
        assertThat(countSnapshots()).isZero();
    }

    // ==================================================================
    // TC-A4：列表与详情
    // ==================================================================

    @Test
    @DisplayName("TC-A4：列表按版本倒序分页，返回摘要而不是完整正文")
    void shouldPageSnapshots() throws Exception {
        String admin = login("admin", "123456");
        updateTitle(admin, "制度手册-v2.txt");
        updateContent(admin, "很长很长的一篇正文".repeat(20));

        JsonNode page = data(get("/api/doc/snapshot/list")
                .param("docId", String.valueOf(DOC_ID))
                .param("size", "10")
                .header("Authorization", "Bearer " + admin));

        assertThat(page.path("total").asLong()).isEqualTo(2L);
        JsonNode first = page.path("records").get(0);
        assertThat(first.path("version").asInt()).as("列表按版本倒序").isEqualTo(2);
        assertThat(first.path("createBy").asText()).isEqualTo("admin");
        assertThat(first.path("docTitle").asText()).isEqualTo("制度手册-v2.txt");
        assertThat(first.path("contentPreview").asText())
                .as("摘要应截断并带省略号")
                .hasSize(81)
                .endsWith("…");
        assertThat(first.path("docContent").isMissingNode())
                .as("列表不返回完整正文")
                .isTrue();
        assertThat(page.path("records").get(1).path("version").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("TC-A4：详情返回完整正文与元信息")
    void shouldReturnSnapshotDetail() throws Exception {
        String admin = login("admin", "123456");
        updateTitle(admin, "制度手册-v2.txt");
        Long snapshotId = latestSnapshotId();

        JsonNode detail = data(get("/api/doc/snapshot/" + snapshotId)
                .header("Authorization", "Bearer " + admin));

        assertThat(detail.path("version").asInt()).isEqualTo(1);
        assertThat(detail.path("docTitle").asText()).isEqualTo("制度手册-v2.txt");
        assertThat(detail.path("docContent").asText())
                .isEqualTo("第一段：年假需提前三个工作日申请。\n第二段：病假需提供医院证明。");
        assertThat(detail.path("chunkCount").asInt()).isEqualTo(2);
        assertThat(detail.path("createBy").asText()).isEqualTo("admin");
        assertThat(detail.path("createTime").isMissingNode()).isFalse();
    }

    // ==================================================================
    // TC-A5：回滚
    // ==================================================================

    @Test
    @DisplayName("TC-A5：回滚恢复标题与正文，并自动生成新版本快照")
    void shouldRestoreSnapshot() throws Exception {
        String admin = login("admin", "123456");
        // v1：标题 制度手册-v1.txt，正文为原始两段
        updateTitle(admin, "制度手册-v1.txt");
        Long v1Id = latestSnapshotId();
        // v2：把正文改成"改坏了的正文"
        updateContent(admin, "改坏了的正文");

        JsonNode result = data(post("/api/doc/snapshot/" + v1Id + "/restore")
                .header("Authorization", "Bearer " + admin));

        assertThat(result.path("changed").asBoolean()).isTrue();
        assertThat(result.path("restoredFromVersion").asInt()).isEqualTo(1);
        assertThat(result.path("newVersion").asInt()).as("回滚本身也要产生新版本").isEqualTo(3);
        assertThat(result.path("docTitle").asText()).isEqualTo("制度手册-v1.txt");

        assertThat(jdbcTemplate.queryForObject("SELECT file_name FROM kb_document WHERE id = ?",
                String.class, DOC_ID)).isEqualTo("制度手册-v1.txt");
        assertThat(jdbcTemplate.queryForObject("SELECT content FROM kb_chunk WHERE doc_id = ?",
                String.class, DOC_ID))
                .isEqualTo("第一段：年假需提前三个工作日申请。\n第二段：病假需提供医院证明。");
        assertThat(countSnapshots()).isEqualTo(3);
        assertThat(columnWhereVersion("remark", 3)).isEqualTo("回滚自 v1");
    }

    @Test
    @DisplayName("TC-A5：内容已与目标版本一致时幂等返回（不新增版本）")
    void shouldRestoreIdempotently() throws Exception {
        String admin = login("admin", "123456");
        updateTitle(admin, "制度手册-v1.txt");
        Long v1Id = latestSnapshotId();

        JsonNode first = data(post("/api/doc/snapshot/" + v1Id + "/restore")
                .header("Authorization", "Bearer " + admin));
        assertThat(first.path("changed").asBoolean()).isFalse();
        assertThat(first.path("newVersion").isMissingNode() || first.path("newVersion").isNull())
                .as("未产生新版本（响应体按 non_null 约定省略该字段）")
                .isTrue();
        assertThat(countSnapshots()).as("内容已一致，不产生新版本").isEqualTo(1);

        // 再点一次同样不产生版本
        data(post("/api/doc/snapshot/" + v1Id + "/restore")
                .header("Authorization", "Bearer " + admin));
        assertThat(countSnapshots()).isEqualTo(1);
    }

    // ==================================================================
    // TC-A6：异常与校验
    // ==================================================================

    @Test
    @DisplayName("TC-A6：文档不存在 / 快照不存在 → 30003 / 30014")
    void shouldReportNotFound() throws Exception {
        String admin = login("admin", "123456");

        mockMvc.perform(get("/api/doc/snapshot/list")
                        .param("docId", String.valueOf(MISSING_DOC_ID))
                        .header("Authorization", "Bearer " + admin))
                .andExpect(jsonPath("$.code").value(30003));

        mockMvc.perform(get("/api/doc/snapshot/998000000000009998")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(jsonPath("$.code").value(30014));

        mockMvc.perform(post("/api/doc/snapshot/998000000000009998/restore")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(jsonPath("$.code").value(30014));
    }

    @Test
    @DisplayName("TC-A6：跨知识库快照被拒绝（快照 kbId 与文档 kbId 不一致）")
    void shouldRejectCrossKbRestore() throws Exception {
        String admin = login("admin", "123456");
        updateTitle(admin, "制度手册-v1.txt");
        Long snapshotId = latestSnapshotId();
        // 人为把快照的 kb_id 改成另一个知识库，模拟"别人的快照"
        jdbcTemplate.update("UPDATE kb_doc_snapshot SET kb_id = 999999 WHERE id = ?", snapshotId);

        mockMvc.perform(post("/api/doc/snapshot/" + snapshotId + "/restore")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(jsonPath("$.code").value(30003))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("不属于同一知识库")));
    }

    // ==================================================================
    // TC-A7：权限沿用既有 RBAC
    // ==================================================================

    @Test
    @DisplayName("TC-A7：只读账号对更新/列表/详情/回滚均返回 20002")
    void shouldRespectPermissionCodes() throws Exception {
        String admin = login("admin", "123456");
        updateTitle(admin, "制度手册-v1.txt");
        Long snapshotId = latestSnapshotId();
        String viewer = login("viewer", "123456");

        mockMvc.perform(patch("/api/documents/" + DOC_ID)
                        .header("Authorization", "Bearer " + viewer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileName\":\"x.txt\"}"))
                .andExpect(jsonPath("$.code").value(20002));

        mockMvc.perform(get("/api/doc/snapshot/list")
                        .param("docId", String.valueOf(DOC_ID))
                        .header("Authorization", "Bearer " + viewer))
                .andExpect(jsonPath("$.code").value(20002));

        mockMvc.perform(get("/api/doc/snapshot/" + snapshotId)
                        .header("Authorization", "Bearer " + viewer))
                .andExpect(jsonPath("$.code").value(20002));

        mockMvc.perform(post("/api/doc/snapshot/" + snapshotId + "/restore")
                        .header("Authorization", "Bearer " + viewer))
                .andExpect(jsonPath("$.code").value(20002));
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    /**
     * 调用更新接口（只改标题）。
     *
     * @param token    令牌
     * @param fileName 新标题
     * @throws Exception 请求异常
     */
    private void updateTitle(String token, String fileName) throws Exception {
        mockMvc.perform(patch("/api/documents/" + DOC_ID)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileName\":\"" + fileName + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
    }

    /**
     * 调用更新接口（只改内容）。
     *
     * @param token   令牌
     * @param content 新正文
     * @throws Exception 请求异常
     */
    private void updateContent(String token, String content) throws Exception {
        mockMvc.perform(patch("/api/documents/" + DOC_ID)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of("content", content))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
    }

    /**
     * 取最近一次生成的快照ID。
     *
     * @return 快照ID
     */
    private Long latestSnapshotId() {
        return jdbcTemplate.queryForObject(
                "SELECT id FROM kb_doc_snapshot WHERE doc_id = ? ORDER BY version DESC LIMIT 1",
                Long.class, DOC_ID);
    }

    /**
     * 统计 fixture 文档的快照数。
     *
     * @return 快照数
     */
    private int countSnapshots() {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM kb_doc_snapshot WHERE doc_id = ?", Integer.class, DOC_ID);
        return count == null ? 0 : count;
    }

    /**
     * 取最新版本快照的两列（用 | 连接，便于一次断言）。
     *
     * @param first  第一列
     * @param second 第二列（可空）
     * @return "值1|值2" 或单值
     */
    private String column(String first, String second) {
        String sql = second == null
                ? "SELECT " + first + " FROM kb_doc_snapshot WHERE doc_id = ?"
                : "SELECT " + first + ", " + second + " FROM kb_doc_snapshot WHERE doc_id = ?";
        return jdbcTemplate.queryForObject(sql, (rs, rowNum) ->
                second == null ? rs.getString(1) : rs.getString(1) + "|" + rs.getString(2), DOC_ID);
    }

    /**
     * 取指定版本的某一列。
     *
     * @param column  列名
     * @param version 版本号
     * @return 列值
     */
    private String columnWhereVersion(String column, int version) {
        return jdbcTemplate.queryForObject(
                "SELECT " + column + " FROM kb_doc_snapshot WHERE doc_id = ? AND version = ?",
                String.class, DOC_ID, version);
    }

    /**
     * 插入一条 fixture 切片。
     *
     * @param index   切片序号
     * @param content 正文
     */
    private void insertChunk(int index, String content) {
        jdbcTemplate.update("INSERT INTO kb_chunk "
                        + "(id, doc_id, kb_id, chunk_index, content, content_length, char_start, char_end, "
                        + "token_count, vector_status, create_time, update_time) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 10, 1, ?, ?)",
                DOC_ID * 10 + index, DOC_ID, KB_ID, index, content, content.length(), 0, content.length(),
                LocalDateTime.now(), LocalDateTime.now());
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
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data");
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
