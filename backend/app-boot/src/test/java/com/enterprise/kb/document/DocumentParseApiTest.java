package com.enterprise.kb.document;

import com.enterprise.kb.document.entity.KbDocument;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import com.enterprise.kb.storage.ObjectStorageClient;
import com.enterprise.kb.storage.StorageProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 文档解析接口集成测试。
 *
 * <p><b>本测试类刻意不加 {@code @Transactional}</b>：解析在异步线程执行，
 * 而异步线程用的是另一条数据库连接，看不到测试事务里未提交的数据——
 * 若加事务，异步任务会读到"文档不存在"直接跳过，测试就变成了假绿。
 * 因此这里提交真实数据，并在 {@link #cleanUp()} 中用 JdbcTemplate 物理清理，
 * 保证可重复执行且不污染其他测试。</p>
 *
 * <p>存储使用测试专属桶，测试类结束后清空。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = "kb.minio.bucket=kb-documents-test")
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@org.junit.jupiter.api.Tag("integration")
class DocumentParseApiTest {

    /** 初始化数据中的固定ID */
    private static final long PRIVATE_KB_ID = 1L;
    private static final long PUBLIC_KB_ID = 2L;
    private static final long ADMIN_USER_ID = 1L;
    private static final long ROLE_KB_MANAGER_ID = 2L;

    /** 等待异步解析完成的最长秒数 */
    private static final int PARSE_TIMEOUT_SECONDS = 30;

    private static final String KB_MANAGER_USERNAME = "it_parse_kb_manager";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectStorageClient storageClient;

    @Autowired
    private StorageProperties storageProperties;

    @Autowired
    private PasswordEncoder passwordEncoder;

    /** 本次测试创建的文档ID，用于逐条清理 */
    private final List<Long> createdDocumentIds = new ArrayList<>();

    /** 测试用知识库管理员用户ID */
    private Long kbManagerUserId;

    @BeforeAll
    void prepareKbManagerUser() {
        // 该用户拥有 doc:parse（ROLE_KB_MANAGER），但不是私有知识库 1 的成员，
        // 用于验证「功能权限通过、数据权限不通过」的场景
        jdbcTemplate.update("DELETE FROM sys_user WHERE username = ?", KB_MANAGER_USERNAME);
        jdbcTemplate.update("INSERT INTO sys_user (id, username, password, nickname, status) VALUES (?, ?, ?, ?, 1)",
                900000000000000001L, KB_MANAGER_USERNAME,
                passwordEncoder.encode("123456"), "解析测试用知识库管理员");
        kbManagerUserId = 900000000000000001L;
        jdbcTemplate.update("INSERT INTO sys_user_role (id, user_id, role_id) VALUES (?, ?, ?)",
                900000000000000002L, kbManagerUserId, ROLE_KB_MANAGER_ID);
    }

    @AfterAll
    void tearDown() {
        jdbcTemplate.update("DELETE FROM sys_user_role WHERE user_id = ?", kbManagerUserId);
        jdbcTemplate.update("DELETE FROM sys_user WHERE id = ?", kbManagerUserId);
        wipeTestBucket();
    }

    @AfterEach
    void cleanUp() {
        for (Long documentId : createdDocumentIds) {
            jdbcTemplate.update("DELETE FROM kb_chunk WHERE doc_id = ?", documentId);
            jdbcTemplate.update("DELETE FROM kb_document WHERE id = ?", documentId);
        }
        createdDocumentIds.clear();
        // 文档计数按实际存活文档重算，避免测试之间互相影响
        for (Long kbId : List.of(PRIVATE_KB_ID, PUBLIC_KB_ID)) {
            jdbcTemplate.update(
                    "UPDATE kb_knowledge_base SET doc_count = "
                            + "(SELECT COUNT(*) FROM kb_document WHERE kb_id = ? AND deleted = 0) WHERE id = ?",
                    kbId, kbId);
        }
    }

    // ==================================================================
    // 正常链路
    // ==================================================================

    @Test
    @DisplayName("文本文件解析全链路：提交解析 → 轮询成功 → 切片可查且偏移可溯源")
    void shouldParseTextDocumentAndExposeChunks() throws Exception {
        String token = login("admin", "123456");
        String content = "企业智能知识库系统制度说明。\n\n本文件用于验证解析与切片链路。"
                + "\n\n第三段内容用于确保产生多个切片并保留段落结构。";
        long documentId = uploadText(token, PRIVATE_KB_ID, "制度说明.txt", content);

        // 触发解析：接口应立即返回，不阻塞在解析上
        mockMvc.perform(post("/api/documents/" + documentId + "/parse")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.message").value("已提交解析任务"));

        JsonNode parseStatus = waitForParseFinished(documentId, token);
        assertThat(parseStatus.path("status").asInt()).isEqualTo(KbDocument.STATUS_SUCCESS);
        assertThat(parseStatus.path("statusDesc").asText()).isEqualTo("解析成功");
        assertThat(parseStatus.path("chunkCount").asInt()).isGreaterThan(0);
        assertThat(parseStatus.path("errorMsg").isMissingNode()
                || parseStatus.path("errorMsg").isNull()).isTrue();

        // 切片内容与偏移
        String chunksBody = mockMvc.perform(get("/api/documents/" + documentId + "/chunks")
                        .param("current", "1").param("size", "50")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode records = objectMapper.readTree(chunksBody).path("data").path("records");
        assertThat(records.size()).isGreaterThan(0);
        assertThat(objectMapper.readTree(chunksBody).path("data").path("total").asInt())
                .isEqualTo(parseStatus.path("chunkCount").asInt());

        String normalized = records.get(0).path("content").asText();
        assertThat(normalized).isNotBlank();
        for (int i = 0; i < records.size(); i++) {
            JsonNode chunk = records.get(i);
            assertThat(chunk.path("chunkIndex").asInt()).isEqualTo(i);
            assertThat(chunk.path("charEnd").asInt()).isGreaterThan(chunk.path("charStart").asInt());
            assertThat(chunk.path("contentLength").asInt()).isEqualTo(chunk.path("content").asText().length());
            assertThat(chunk.path("tokenCount").asInt()).isPositive();
            // 阶段5 将据此做向量化，此处必须处于"待向量化"
            assertThat(chunk.path("vectorStatus").asInt()).isZero();
        }

        // ★ 关键断言：切片的 create_by 必须是触发解析的用户。
        // 异步线程默认拿不到 SecurityContext，只有 TaskDecorator 生效才可能写入该字段，
        // 因此这一条断言就是"技术债 R-4 已修复"的可执行证据。
        Long chunkCreator = jdbcTemplate.queryForObject(
                "SELECT create_by FROM kb_chunk WHERE doc_id = ? ORDER BY chunk_index LIMIT 1",
                Long.class, documentId);
        assertThat(chunkCreator)
                .as("异步线程内的审计字段应记录为触发解析的用户，证明安全上下文已传递")
                .isEqualTo(ADMIN_USER_ID);
    }

    @Test
    @DisplayName("重新解析应整批替换切片而不是累加")
    void reParseShouldReplaceChunks() throws Exception {
        String token = login("admin", "123456");
        long documentId = uploadText(token, PRIVATE_KB_ID, "重复解析.txt",
                "第一段内容。\n\n第二段内容。\n\n第三段内容。");

        triggerAndWait(documentId, token);
        int firstCount = chunkCount(documentId);
        assertThat(firstCount).isGreaterThan(0);

        triggerAndWait(documentId, token);

        assertThat(chunkCount(documentId)).isEqualTo(firstCount);
        // 序号必须仍然从 0 连续（唯一索引 uk_chunk_doc_index 也依赖这一点）
        List<Integer> indexes = jdbcTemplate.queryForList(
                "SELECT chunk_index FROM kb_chunk WHERE doc_id = ? ORDER BY chunk_index", Integer.class, documentId);
        for (int i = 0; i < indexes.size(); i++) {
            assertThat(indexes.get(i)).isEqualTo(i);
        }
    }

    @Test
    @DisplayName("切片分页应生效")
    void chunkPaginationShouldWork() throws Exception {
        String token = login("admin", "123456");
        long documentId = uploadText(token, PRIVATE_KB_ID, "分页.txt",
                "第一段。\n\n第二段。\n\n第三段。\n\n第四段。\n\n第五段。");
        triggerAndWait(documentId, token);

        mockMvc.perform(get("/api/documents/" + documentId + "/chunks")
                        .param("current", "1").param("size", "1")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.records.length()").value(1))
                .andExpect(jsonPath("$.data.size").value(1));
    }

    // ==================================================================
    // 失败场景
    // ==================================================================

    @Test
    @DisplayName("无文本层的 PDF 应解析失败，并提示可能是扫描件")
    void blankPdfShouldFailWithScanHint() throws Exception {
        String token = login("admin", "123456");
        long documentId = uploadPdf(token, PRIVATE_KB_ID, "扫描件.pdf", createBlankPdf());

        mockMvc.perform(post("/api/documents/" + documentId + "/parse")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));

        JsonNode parseStatus = waitForParseFinished(documentId, token);
        assertThat(parseStatus.path("status").asInt()).isEqualTo(KbDocument.STATUS_FAILED);
        assertThat(parseStatus.path("statusDesc").asText()).isEqualTo("解析失败");
        assertThat(parseStatus.path("errorMsg").asText())
                .as("失败原因必须明确指向扫描件，而不是含糊的'解析失败'")
                .contains("扫描件");
        assertThat(parseStatus.path("chunkCount").asInt()).isZero();
    }

    @Test
    @DisplayName("解析成功后再次触发：解析中状态应被拒绝（30011）")
    void triggerWhileParsingShouldBeRejected() throws Exception {
        String token = login("admin", "123456");
        long documentId = uploadText(token, PRIVATE_KB_ID, "解析中.txt", "内容用于占位。");
        // 直接把状态置为「解析中」，模拟另一个解析任务正在进行
        jdbcTemplate.update("UPDATE kb_document SET status = ? WHERE id = ?",
                KbDocument.STATUS_PARSING, documentId);

        mockMvc.perform(post("/api/documents/" + documentId + "/parse")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(30011))
                .andExpect(jsonPath("$.message").value("文档正在解析中，请稍后再试"));
    }

    @Test
    @DisplayName("对不存在的文档触发解析、查询状态与切片都应返回 30003")
    void operationsOnMissingDocumentShouldFail() throws Exception {
        String token = login("admin", "123456");
        long missingId = 99999999L;

        mockMvc.perform(post("/api/documents/" + missingId + "/parse")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(30003));
        mockMvc.perform(get("/api/documents/" + missingId + "/parse-status")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(30003));
        mockMvc.perform(get("/api/documents/" + missingId + "/chunks")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(30003));
    }

    // ==================================================================
    // 权限
    // ==================================================================

    @Test
    @DisplayName("只读用户没有 doc:parse 功能权限，触发解析应返回 20002")
    void viewerCannotTriggerParse() throws Exception {
        String adminToken = login("admin", "123456");
        long documentId = uploadText(adminToken, PRIVATE_KB_ID, "权限.txt", "权限验证内容。");
        String viewerToken = login("viewer", "123456");

        mockMvc.perform(post("/api/documents/" + documentId + "/parse")
                        .header("Authorization", "Bearer " + viewerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20002));
    }

    @Test
    @DisplayName("有 doc:parse 但无该知识库写权限时，触发解析应返回 30002")
    void kbManagerWithoutWriteCannotTriggerParse() throws Exception {
        String adminToken = login("admin", "123456");
        long documentId = uploadText(adminToken, PRIVATE_KB_ID, "越权解析.txt", "越权验证内容。");
        String managerToken = login(KB_MANAGER_USERNAME, "123456");

        mockMvc.perform(post("/api/documents/" + documentId + "/parse")
                        .header("Authorization", "Bearer " + managerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(30002))
                .andExpect(jsonPath("$.message").value("无权访问该知识库"));
    }

    @Test
    @DisplayName("只读用户对私有知识库的解析状态与切片均不可读（30002）")
    void viewerCannotReadParseResultOfPrivateKb() throws Exception {
        String adminToken = login("admin", "123456");
        long documentId = uploadText(adminToken, PRIVATE_KB_ID, "私有解析.txt", "私有内容。");
        triggerAndWait(documentId, adminToken);
        String viewerToken = login("viewer", "123456");

        mockMvc.perform(get("/api/documents/" + documentId + "/parse-status")
                        .header("Authorization", "Bearer " + viewerToken))
                .andExpect(jsonPath("$.code").value(30002));
        mockMvc.perform(get("/api/documents/" + documentId + "/chunks")
                        .header("Authorization", "Bearer " + viewerToken))
                .andExpect(jsonPath("$.code").value(30002));
    }

    // ==================================================================
    // 与文档生命周期的集成
    // ==================================================================

    @Test
    @DisplayName("删除文档应同时物理清理其切片，不留孤儿数据")
    void deleteDocumentShouldRemoveChunks() throws Exception {
        String token = login("admin", "123456");
        long documentId = uploadText(token, PRIVATE_KB_ID, "待删除解析.txt", "删除验证内容。");
        triggerAndWait(documentId, token);
        assertThat(chunkCount(documentId)).isGreaterThan(0);

        mockMvc.perform(delete("/api/documents/" + documentId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));

        assertThat(chunkCount(documentId)).isZero();
        // 接口做的是逻辑删除，行仍在表里；这里补一次物理清理，
        // 避免测试反复运行时不断堆积软删记录（id 保留在列表中由 @AfterEach 处理）
    }

    // ==================================================================
    // 测试辅助
    // ==================================================================

    /**
     * 触发解析并等待结束。
     *
     * @param documentId 文档ID
     * @param token      令牌
     * @throws Exception 请求失败
     */
    private void triggerAndWait(long documentId, String token) throws Exception {
        mockMvc.perform(post("/api/documents/" + documentId + "/parse")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));
        JsonNode status = waitForParseFinished(documentId, token);
        assertThat(status.path("status").asInt())
                .as("解析未成功：%s", status)
                .isEqualTo(KbDocument.STATUS_SUCCESS);
    }

    /**
     * 轮询解析状态直到结束（成功或失败）。
     *
     * @param documentId     文档ID
     * @param token          令牌
     * @return 最终的 data 节点
     * @throws Exception 请求失败或超时
     */
    private JsonNode waitForParseFinished(long documentId, String token) throws Exception {
        long deadline = System.currentTimeMillis() + PARSE_TIMEOUT_SECONDS * 1000L;
        JsonNode data = null;
        while (System.currentTimeMillis() < deadline) {
            String body = mockMvc.perform(get("/api/documents/" + documentId + "/parse-status")
                            .header("Authorization", "Bearer " + token))
                    .andExpect(jsonPath("$.code").value(0))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            data = objectMapper.readTree(body).path("data");
            int status = data.path("status").asInt();
            if (status == KbDocument.STATUS_SUCCESS || status == KbDocument.STATUS_FAILED) {
                return data;
            }
            Thread.sleep(100L);
        }
        throw new AssertionError("等待解析完成超时（" + PARSE_TIMEOUT_SECONDS + "s），最后状态=" + data);
    }

    /**
     * 上传文本文件并登记待清理的文档ID。
     *
     * @param token    令牌
     * @param kbId     知识库ID
     * @param fileName 文件名
     * @param content  内容
     * @return 文档ID
     * @throws Exception 请求失败
     */
    private long uploadText(String token, long kbId, String fileName, String content) throws Exception {
        return upload(token, kbId, fileName, content.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 上传 PDF 文件并登记待清理的文档ID。
     *
     * @param token    令牌
     * @param kbId     知识库ID
     * @param fileName 文件名
     * @param bytes    PDF 字节
     * @return 文档ID
     * @throws Exception 请求失败
     */
    private long uploadPdf(String token, long kbId, String fileName, byte[] bytes) throws Exception {
        return upload(token, kbId, fileName, bytes);
    }

    /**
     * 通过直传接口上传文件。
     *
     * @param token    令牌
     * @param kbId     知识库ID
     * @param fileName 文件名
     * @param bytes    文件内容
     * @return 文档ID
     * @throws Exception 请求失败
     */
    private long upload(String token, long kbId, String fileName, byte[] bytes) throws Exception {
        String body = mockMvc.perform(multipart("/api/documents/upload/simple")
                        .file(new MockMultipartFile("file", fileName, "application/octet-stream", bytes))
                        .param("kbId", String.valueOf(kbId))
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
     * 查询文档当前切片数。
     *
     * @param documentId 文档ID
     * @return 切片数
     */
    private int chunkCount(long documentId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM kb_chunk WHERE doc_id = ?", Integer.class, documentId);
        return count == null ? 0 : count;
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
     * 生成一张空白页 PDF（模拟无文本层的扫描件）。
     *
     * @return PDF 字节
     */
    private byte[] createBlankPdf() {
        try (PDDocument document = new PDDocument()) {
            document.addPage(new PDPage());
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            document.save(output);
            return output.toByteArray();
        } catch (Exception ex) {
            throw new IllegalStateException("生成空白 PDF 失败", ex);
        }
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
            System.out.println("[DocumentParseApiTest] 清理测试桶失败（忽略）：" + ex.getMessage());
        }
    }
}
