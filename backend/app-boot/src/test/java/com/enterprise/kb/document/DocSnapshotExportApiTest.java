package com.enterprise.kb.document;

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

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P2-24】文档快照导出接口验收测试（真实数据库 + 真实流式响应）。
 *
 * <p>覆盖：单快照 markdown（响应头文件名 + 元信息 + 正文）、**超大快照截断标注**、
 * zip 打包（index.md + 每版本一个 md）、异常码（30014 / 30003）、权限（20002）与导出审计。</p>
 *
 * <p>把 {@code kb.doc.snapshot.export.max-snapshot-size} 压到 1KB，便于构造"截断"场景。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.doc.snapshot.export.max-snapshot-size=1KB"
})
@AutoConfigureMockMvc
@DisplayName("P2-24：文档快照导出接口")
@org.junit.jupiter.api.Tag("integration")
class DocSnapshotExportApiTest {

    /** 演示知识库（admin 是 owner，读权限成立） */
    private static final long KB_ID = 1L;

    /** fixture 文档ID */
    private static final long DOC_ID = 998_500_000_000_000_001L;

    private static final long FIXTURE_BASE = 998_500_000_000_000_000L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void prepareFixture() {
        cleanFixture();
        insertDocument();
        insertSnapshot(1, "第一版正文", LocalDateTime.now().minusHours(2), "更新标题");
        insertSnapshot(2, "第二版正文", LocalDateTime.now().minusHours(1), "更新内容");
    }

    @AfterEach
    void cleanFixture() {
        jdbcTemplate.update("DELETE FROM kb_doc_snapshot WHERE doc_id BETWEEN ? AND ?",
                FIXTURE_BASE, FIXTURE_BASE + 99);
        jdbcTemplate.update("DELETE FROM kb_document WHERE id BETWEEN ? AND ?", FIXTURE_BASE, FIXTURE_BASE + 99);
    }

    /**
     * 插入文档 fixture（打包导出要求文档存在，用于校验归属与读权限）。
     */
    private void insertDocument() {
        jdbcTemplate.update("INSERT INTO kb_document "
                        + "(id, kb_id, file_name, file_ext, content_type, file_size, file_md5, bucket, object_key, "
                        + "status, chunk_count, uploader_id, create_time, update_time, create_by, deleted) "
                        + "VALUES (?, ?, 'p224-fixture.txt', 'txt', 'text/plain', 32, ?, 'kb-documents', ?, "
                        + "2, 2, 1, ?, ?, 1, 0)",
                DOC_ID, KB_ID, String.format("%032x", DOC_ID), "1/p224-" + DOC_ID + ".txt",
                LocalDateTime.now(), LocalDateTime.now());
    }

    // ==================================================================
    // TC-X1：单快照导出
    // ==================================================================

    @Test
    @DisplayName("TC-X1：单快照导出为 markdown 流，响应头带文件名，头部含完整元信息")
    void shouldExportSingleSnapshot() throws Exception {
        String admin = login("admin", "123456");

        MvcResult result = performStreaming(get("/api/doc/snapshot/" + snapshotId(1) + "/export")
                .header("Authorization", "Bearer " + admin));

        assertThat(result.getResponse().getContentType()).contains("text/markdown");
        assertThat(result.getResponse().getHeader("Content-Disposition"))
                .contains("attachment; filename=\"doc-" + DOC_ID + "-v1.md\"");

        String md = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(md).startsWith("# 文档快照 v1");
        assertThat(md).contains("| 知识库ID | " + KB_ID + " |")
                .contains("| 文档ID | " + DOC_ID + " |")
                .contains("| 版本号 | v1 |")
                .contains("| 创建人 | admin |")
                .contains("| 切片数量 | 2 |")
                .contains("| 是否截断 | 否 |")
                .contains("第一版正文");
    }

    @Test
    @DisplayName("TC-X2：正文超过 1KB 上限时截断，并在头部与末尾标注原始体积")
    void shouldTruncateOversizedSnapshot() throws Exception {
        String admin = login("admin", "123456");
        String huge = "长".repeat(2000); // 6000 字节 > 1KB
        insertSnapshot(3, huge, LocalDateTime.now(), "超大正文");

        MvcResult result = performStreaming(get("/api/doc/snapshot/" + snapshotId(3) + "/export")
                .header("Authorization", "Bearer " + admin));

        String md = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(md).contains("| 是否截断 | 是（内容已截断） |")
                .contains("原始正文 6000 字节")
                .contains("内容已截断");
        // 正文体积列显示"实际/原始"
        assertThat(md).containsPattern("\\| 正文体积 \\| \\d+ / 6000 字节 \\|");
    }

    // ==================================================================
    // TC-X3：zip 打包导出
    // ==================================================================

    @Test
    @DisplayName("TC-X3：打包导出 zip 含 index.md 与每版本一个 md，清单列出全部版本与摘要")
    void shouldExportZip() throws Exception {
        String admin = login("admin", "123456");

        MvcResult result = performStreaming(get("/api/doc/snapshot/doc/" + DOC_ID + "/export-zip")
                .header("Authorization", "Bearer " + admin));

        assertThat(result.getResponse().getContentType()).contains("application/zip");
        assertThat(result.getResponse().getHeader("Content-Disposition"))
                .contains("doc-" + DOC_ID + "-snapshots.zip");

        Map<String, String> entries = readZip(result.getResponse().getContentAsByteArray());
        assertThat(entries).containsOnlyKeys("index.md", "v1.md", "v2.md");
        assertThat(entries.get("index.md"))
                .contains("# 文档历史版本快照清单")
                .contains("| 文档ID | " + DOC_ID + " |")
                .contains("| 版本数量 | 2 |")
                .contains("| v2 |")
                .contains("| v1 |")
                .contains("v2.md");
        assertThat(entries.get("v1.md")).contains("# 文档快照 v1").contains("第一版正文");
        assertThat(entries.get("v2.md")).contains("# 文档快照 v2").contains("第二版正文");
    }

    // ==================================================================
    // TC-X4：异常与权限
    // ==================================================================

    @Test
    @DisplayName("TC-X4：快照不存在 → 30014；文档不存在（zip）→ 30003")
    void shouldReportNotFound() throws Exception {
        String admin = login("admin", "123456");

        mockMvc.perform(get("/api/doc/snapshot/998500000000009998/export")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(30014));

        mockMvc.perform(get("/api/doc/snapshot/doc/998500000000009998/export-zip")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(30003));
    }

    @Test
    @DisplayName("TC-X4：无 doc:snapshot:export 权限（只读账号）两个导出接口均 20002")
    void shouldRespectExportPermission() throws Exception {
        String viewer = login("viewer", "123456");

        mockMvc.perform(get("/api/doc/snapshot/" + snapshotId(1) + "/export")
                        .header("Authorization", "Bearer " + viewer))
                .andExpect(jsonPath("$.code").value(20002));

        mockMvc.perform(get("/api/doc/snapshot/doc/" + DOC_ID + "/export-zip")
                        .header("Authorization", "Bearer " + viewer))
                .andExpect(jsonPath("$.code").value(20002));
    }

    // ==================================================================
    // TC-X5：审计
    // ==================================================================

    @Test
    @DisplayName("TC-X5：导出写 SNAPSHOT_EXPORT 审计（导出类型 + 快照ID/文档ID + 体积上限）")
    void shouldWriteExportAudit() throws Exception {
        String admin = login("admin", "123456");

        performStreaming(get("/api/doc/snapshot/" + snapshotId(1) + "/export")
                .header("Authorization", "Bearer " + admin));
        performStreaming(get("/api/doc/snapshot/doc/" + DOC_ID + "/export-zip")
                .header("Authorization", "Bearer " + admin));

        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT action, module, result, kb_id, doc_id, after_snapshot FROM sys_operation_audit_log "
                        + "WHERE action = 'SNAPSHOT_EXPORT' AND doc_id = ? ORDER BY id DESC LIMIT 2",
                DOC_ID);

        assertThat(rows).as("两次导出各留一条审计").hasSize(2);
        // 审计是异步线程写的，两条记录的 operate_time 可能同秒，因此按内容而不是顺序归类
        Map<String, Object> zip = rows.stream()
                .filter(row -> String.valueOf(row.get("after_snapshot")).contains("\"exportType\":\"ZIP\""))
                .findFirst().orElseThrow();
        Map<String, Object> single = rows.stream()
                .filter(row -> String.valueOf(row.get("after_snapshot")).contains("\"exportType\":\"SINGLE\""))
                .findFirst().orElseThrow();
        assertThat(zip.get("module")).isEqualTo("DOCUMENT");
        assertThat(zip.get("result")).isEqualTo("SUCCESS");
        assertThat(((Number) zip.get("kb_id")).longValue()).isEqualTo(KB_ID);
        assertThat(String.valueOf(zip.get("after_snapshot")))
                .contains("\"exportType\":\"ZIP\"").contains("\"snapshotCount\":2");
        assertThat(String.valueOf(single.get("after_snapshot")))
                .contains("\"exportType\":\"SINGLE\"").contains("\"snapshotId\":\"" + snapshotId(1) + "\"")
                .contains("maxSnapshotSizeBytes");
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    /**
     * 执行导出接口（同步流式：controller 直接写响应输出流，无需 async 派发）。
     *
     * @param builder 请求构造器
     * @return 结果（含完整响应体）
     * @throws Exception 请求异常
     */
    private MvcResult performStreaming(
            org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder builder) throws Exception {
        return mockMvc.perform(builder)
                .andExpect(status().isOk())
                .andReturn();
    }

    /**
     * 读取 zip 字节为"条目名 → 文本内容"。
     *
     * @param bytes zip 字节
     * @return 条目映射
     * @throws Exception 解析失败
     */
    private Map<String, String> readZip(byte[] bytes) throws Exception {
        Map<String, String> entries = new LinkedHashMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                entries.put(entry.getName(), new String(zip.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return entries;
    }

    /**
     * 计算 fixture 快照ID（与插入规则保持一致）。
     *
     * @param version 版本号
     * @return 快照ID
     */
    private long snapshotId(int version) {
        return DOC_ID * 100 + version;
    }

    /**
     * 插入快照 fixture。
     *
     * @param version    版本号
     * @param content    正文
     * @param createTime 创建时间
     * @param remark     备注
     */
    private void insertSnapshot(int version, String content, LocalDateTime createTime, String remark) {
        jdbcTemplate.update("INSERT INTO kb_doc_snapshot "
                        + "(id, doc_id, kb_id, version, doc_title, doc_content, chunk_count, "
                        + "create_by, create_time, remark) VALUES (?, ?, ?, ?, ?, ?, 2, 'admin', ?, ?)",
                snapshotId(version), DOC_ID, KB_ID, version, "p224-fixture.txt", content, createTime, remark);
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
