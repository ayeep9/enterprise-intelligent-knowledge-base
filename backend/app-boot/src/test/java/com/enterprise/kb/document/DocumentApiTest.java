package com.enterprise.kb.document;

import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.common.storage.FileStorage;
import com.enterprise.kb.storage.ObjectStorageClient;
import com.enterprise.kb.storage.StorageProperties;
import com.enterprise.kb.knowledgebase.entity.KnowledgeBase;
import com.enterprise.kb.knowledgebase.mapper.KnowledgeBaseMapper;
import com.enterprise.kb.rbac.entity.SysUser;
import com.enterprise.kb.rbac.entity.SysUserRole;
import com.enterprise.kb.rbac.mapper.SysUserMapper;
import com.enterprise.kb.rbac.mapper.SysUserRoleMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.DigestUtils;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 文档接口集成测试。
 *
 * <p>覆盖四类关注点：</p>
 * <ol>
 *     <li><b>上传能力</b>：小文件直传、分片上传全链路、秒传、断点续传</li>
 *     <li><b>校验规则</b>：文件类型白名单、大小上限、缺片检查</li>
 *     <li><b>双层权限</b>：功能权限（doc:upload）+ 知识库数据权限（kb 成员）</li>
 *     <li><b>安全边界</b>：不能操作他人的上传任务</li>
 * </ol>
 *
 * <p>使用测试专属存储桶；数据库写入由 {@code @Transactional} 回滚，
 * 存储对象在测试类结束后统一清理。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = "kb.minio.bucket=kb-documents-test")
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Transactional
@org.junit.jupiter.api.Tag("integration")
class DocumentApiTest {

    /** 初始化数据中的固定ID */
    private static final long PRIVATE_KB_ID = 1L;
    private static final long PUBLIC_KB_ID = 2L;
    private static final long ROLE_KB_MANAGER_ID = 2L;

    private static final int FIVE_MB = 5 * 1024 * 1024;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private FileStorage fileStorage;

    @Autowired
    private ObjectStorageClient storageClient;

    @Autowired
    private StorageProperties storageProperties;

    @Autowired
    private KbDocumentMapper documentMapper;

    @Autowired
    private KnowledgeBaseMapper knowledgeBaseMapper;

    @Autowired
    private SysUserMapper sysUserMapper;

    @Autowired
    private SysUserRoleMapper sysUserRoleMapper;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @AfterAll
    void tearDown() {
        wipeTestBucket();
    }

    // ==================================================================
    // 小文件直传
    // ==================================================================

    @Test
    @DisplayName("直传小文件应生成文档记录，并让知识库文档数 +1")
    void simpleUploadShouldCreateDocument() throws Exception {
        String token = login("admin", "123456");
        byte[] content = "企业智能知识库系统 - 直传测试".getBytes(StandardCharsets.UTF_8);

        long before = docCount(PRIVATE_KB_ID);

        String body = mockMvc.perform(multipart("/api/documents/upload/simple")
                        .file(new MockMultipartFile("file", "制度说明.txt", "text/plain", content))
                        .param("kbId", String.valueOf(PRIVATE_KB_ID))
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.message").value("上传成功"))
                .andExpect(jsonPath("$.data.fileName").value("制度说明.txt"))
                .andExpect(jsonPath("$.data.fileExt").value("txt"))
                .andExpect(jsonPath("$.data.fileSize").value(content.length))
                .andExpect(jsonPath("$.data.status").value(0))
                .andExpect(jsonPath("$.data.statusDesc").value("待解析"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        long documentId = objectMapper.readTree(body).path("data").path("id").asLong();
        assertThat(documentId).isPositive();
        assertThat(docCount(PRIVATE_KB_ID)).isEqualTo(before + 1);

        // 对象确实落到了存储里
        KbDocument document = documentMapper.selectById(documentId);
        assertThat(fileStorage.objectExists(document.getObjectKey())).isTrue();
        assertThat(document.getFileMd5()).isEqualTo(md5(content));
    }

    @Test
    @DisplayName("★后端代理下载：回传原始文件流与 Content-Disposition；越权/不存在走统一响应体")
    void downloadShouldProxyObjectStream() throws Exception {
        String token = login("admin", "123456");
        byte[] content = "代理下载验证：年假需提前三个工作日申请。".getBytes(StandardCharsets.UTF_8);
        long documentId = uploadSimple(token, PRIVATE_KB_ID, "代理下载.txt", content);

        String storedContentType = documentMapper.selectById(documentId).getContentType();

        MvcResult downloaded = mockMvc.perform(get("/api/documents/" + documentId + "/download")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CONTENT_DISPOSITION, containsString("attachment")))
                .andReturn();

        assertThat(downloaded.getResponse().getContentType())
                .as("下载响应应回显文档记录里的 MIME 类型")
                .startsWith(storedContentType);

        assertThat(downloaded.getResponse().getContentAsByteArray())
                .as("后端应回传对象存储中的原始字节（浏览器不再直连 MinIO）")
                .isEqualTo(content);

        // 不存在的文档：仍走统一响应体（HTTP 200 + 30003），不能把错误 JSON 当成文件流返回
        mockMvc.perform(get("/api/documents/999999999999/download")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(30003));

        // 未登录：统一 20001，且绝不能回传文件内容
        mockMvc.perform(get("/api/documents/" + documentId + "/download"))
                .andExpect(jsonPath("$.code").value(20001));
    }

    @Test
    @DisplayName("直传同一文件应命中秒传，返回同一个文档ID且不重复计数")
    void simpleUploadSameFileShouldInstantUpload() throws Exception {
        String token = login("admin", "123456");
        byte[] content = "秒传验证内容".getBytes(StandardCharsets.UTF_8);

        long firstId = uploadSimple(token, PRIVATE_KB_ID, "秒传.txt", content);
        long countAfterFirst = docCount(PRIVATE_KB_ID);

        long secondId = uploadSimple(token, PRIVATE_KB_ID, "秒传.txt", content);

        assertThat(secondId).isEqualTo(firstId);
        assertThat(docCount(PRIVATE_KB_ID)).isEqualTo(countAfterFirst);
    }

    @Test
    @DisplayName("上传不在白名单内的类型应返回 30004")
    void unsupportedExtensionShouldFail() throws Exception {
        String token = login("admin", "123456");

        mockMvc.perform(multipart("/api/documents/upload/simple")
                        .file(new MockMultipartFile("file", "virus.exe", "application/octet-stream",
                                "MZ".getBytes(StandardCharsets.UTF_8)))
                        .param("kbId", String.valueOf(PRIVATE_KB_ID))
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(30004));
    }

    @Test
    @DisplayName("上传前检查时文件超过 500MB 应返回 30005")
    void oversizedFileShouldFail() throws Exception {
        String token = login("admin", "123456");

        mockMvc.perform(post("/api/documents/upload/check")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"kbId\":" + PRIVATE_KB_ID + ",\"fileName\":\"big.pdf\","
                                + "\"fileSize\":629145600,\"fileMd5\":\"" + md5("x".getBytes(StandardCharsets.UTF_8)) + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(30005));
    }

    // ==================================================================
    // 分片上传全链路
    // ==================================================================

    @Test
    @DisplayName("分片上传全链路：check → part → 断点续传可见 → complete → 再 check 命中秒传")
    void chunkedUploadFullLifecycle() throws Exception {
        String token = login("admin", "123456");
        byte[] content = "分片上传链路验证内容".getBytes(StandardCharsets.UTF_8);
        String fileMd5 = md5(content);

        // 1) check：全新上传
        JsonNode check = objectMapper.readTree(mockMvc.perform(post("/api/documents/upload/check")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(checkBody(PRIVATE_KB_ID, "分片.txt", content.length, fileMd5)))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.instantUpload").value(false))
                .andExpect(jsonPath("$.data.totalChunks").value(1))
                .andExpect(jsonPath("$.data.uploadedParts").isEmpty())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
        String uploadId = check.path("uploadId").asText();
        String objectKey = check.path("objectKey").asText();
        assertThat(uploadId).isNotBlank();
        assertThat(objectKey).contains("kb/" + PRIVATE_KB_ID + "/");

        // 2) 上传第 1 片
        mockMvc.perform(multipart("/api/documents/upload/part")
                        .file(new MockMultipartFile("file", "chunk-1", "application/octet-stream", content))
                        .param("uploadId", uploadId)
                        .param("partNumber", "1")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.partNumber").value(1))
                .andExpect(jsonPath("$.data.etag").isNotEmpty());

        // 3) 再次 check：应识别为断点续传，并报出已上传的分片
        mockMvc.perform(post("/api/documents/upload/check")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(checkBody(PRIVATE_KB_ID, "分片.txt", content.length, fileMd5)))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.instantUpload").value(false))
                .andExpect(jsonPath("$.data.uploadId").value(uploadId))
                .andExpect(jsonPath("$.data.uploadedParts[0]").value(1));

        // 4) 合并完成
        String completeBody = mockMvc.perform(post("/api/documents/upload/complete")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"uploadId\":\"" + uploadId + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.message").value("上传成功"))
                .andExpect(jsonPath("$.data.fileName").value("分片.txt"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long documentId = objectMapper.readTree(completeBody).path("data").path("id").asLong();
        assertThat(documentId).isPositive();
        assertThat(fileStorage.objectExists(objectKey)).isTrue();

        // 5) 完成后再次 check：应命中秒传
        mockMvc.perform(post("/api/documents/upload/check")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(checkBody(PRIVATE_KB_ID, "分片.txt", content.length, fileMd5)))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.instantUpload").value(true))
                .andExpect(jsonPath("$.data.documentId").value(documentId));
    }

    @Test
    @DisplayName("缺片时 complete 应返回 30007 并指出缺失的分片序号")
    void completeWithMissingPartsShouldFail() throws Exception {
        String token = login("admin", "123456");
        // 6MB / 5MB 分片 = 2 片，只传第 1 片
        byte[] firstPart = new byte[FIVE_MB];
        String fileMd5 = md5(new byte[FIVE_MB + 1]);

        String checkBody = objectMapper.readTree(mockMvc.perform(post("/api/documents/upload/check")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(checkBody(PRIVATE_KB_ID, "大文件.pdf", FIVE_MB + 1L, fileMd5)))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.totalChunks").value(2))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data").path("uploadId").asText();

        mockMvc.perform(multipart("/api/documents/upload/part")
                        .file(new MockMultipartFile("file", "chunk-1", "application/octet-stream", firstPart))
                        .param("uploadId", checkBody)
                        .param("partNumber", "1")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));

        mockMvc.perform(post("/api/documents/upload/complete")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"uploadId\":\"" + checkBody + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(30007))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("还有 1 个分片未上传")))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("[2]")));
    }

    @Test
    @DisplayName("分片序号超出范围应返回 10001")
    void partNumberOutOfRangeShouldFail() throws Exception {
        String token = login("admin", "123456");
        byte[] content = "越界分片".getBytes(StandardCharsets.UTF_8);
        String uploadId = createUploadTask(token, PRIVATE_KB_ID, "越界.txt", content);

        mockMvc.perform(multipart("/api/documents/upload/part")
                        .file(new MockMultipartFile("file", "chunk-9", "application/octet-stream", content))
                        .param("uploadId", uploadId)
                        .param("partNumber", "9")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(10001));
    }

    @Test
    @DisplayName("中止上传应成功，且不会再生成文档")
    void abortUploadShouldSucceed() throws Exception {
        String token = login("admin", "123456");
        byte[] content = "中止上传验证".getBytes(StandardCharsets.UTF_8);
        String uploadId = createUploadTask(token, PRIVATE_KB_ID, "中止.txt", content);

        mockMvc.perform(post("/api/documents/upload/abort")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"uploadId\":\"" + uploadId + "\"}"))
                .andExpect(jsonPath("$.code").value(0));

        // 任务已结束，再次操作应提示任务失效
        mockMvc.perform(post("/api/documents/upload/complete")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"uploadId\":\"" + uploadId + "\"}"))
                .andExpect(jsonPath("$.code").value(30006));
    }

    @Test
    @DisplayName("不能操作他人的上传任务（越权保护）")
    void cannotOperateOthersUploadTask() throws Exception {
        String adminToken = login("admin", "123456");
        byte[] content = "越权验证内容".getBytes(StandardCharsets.UTF_8);
        String uploadId = createUploadTask(adminToken, PRIVATE_KB_ID, "越权.txt", content);

        String otherToken = loginAsKbManager();

        mockMvc.perform(multipart("/api/documents/upload/part")
                        .file(new MockMultipartFile("file", "chunk-1", "application/octet-stream", content))
                        .param("uploadId", uploadId)
                        .param("partNumber", "1")
                        .header("Authorization", "Bearer " + otherToken))
                .andExpect(jsonPath("$.code").value(30006));
    }

    // ==================================================================
    // 双层权限
    // ==================================================================

    @Test
    @DisplayName("只读用户没有 doc:upload 功能权限，上传应返回 20002")
    void viewerCannotUpload() throws Exception {
        String token = login("viewer", "123456");

        mockMvc.perform(multipart("/api/documents/upload/simple")
                        .file(new MockMultipartFile("file", "公开.txt", "text/plain",
                                "内容".getBytes(StandardCharsets.UTF_8)))
                        .param("kbId", String.valueOf(PUBLIC_KB_ID))
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20002));
    }

    @Test
    @DisplayName("有 doc:upload 但对该知识库无写权限时，上传应返回 30002")
    void uploadWithoutKbWritePermissionShouldFail() throws Exception {
        String token = loginAsKbManager();

        mockMvc.perform(multipart("/api/documents/upload/simple")
                        .file(new MockMultipartFile("file", "别人的库.txt", "text/plain",
                                "内容".getBytes(StandardCharsets.UTF_8)))
                        .param("kbId", String.valueOf(PRIVATE_KB_ID))
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(30002));
    }

    @Test
    @DisplayName("只读用户可查公开知识库文档，查私有知识库返回 30002")
    void viewerCanListPublicKbOnly() throws Exception {
        String token = login("viewer", "123456");

        mockMvc.perform(get("/api/documents")
                        .param("kbId", String.valueOf(PUBLIC_KB_ID))
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.total").value(0));

        mockMvc.perform(get("/api/documents")
                        .param("kbId", String.valueOf(PRIVATE_KB_ID))
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(30002));
    }

    @Test
    @DisplayName("不传 kbId 时应只返回当前用户可见知识库的文档")
    void listWithoutKbIdShouldRespectAccessScope() throws Exception {
        String adminToken = login("admin", "123456");
        String fileName = "私有库文档.txt";
        uploadSimple(adminToken, PRIVATE_KB_ID, fileName, "私有内容".getBytes(StandardCharsets.UTF_8));

        // 管理员可见私有库，因此能看到刚上传的文档。
        // 这里断言"结果中包含该文档"而不是"总数恰好为 1"——后者等价于断言
        // "全系统只有这一份文档"，会被其他测试类遗留的数据误伤。
        String adminBody = mockMvc.perform(get("/api/documents").header("Authorization", "Bearer " + adminToken))
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(collectFileNames(objectMapper.readTree(adminBody).path("data").path("records")))
                .contains(fileName);

        // 只读用户只能看到公开库，私有库的文档不应出现在结果里
        String viewerToken = login("viewer", "123456");
        String viewerBody = mockMvc.perform(get("/api/documents").header("Authorization", "Bearer " + viewerToken))
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(collectFileNames(objectMapper.readTree(viewerBody).path("data").path("records")))
                .doesNotContain(fileName);
    }

    /**
     * 提取文档列表中的文件名。
     *
     * @param records 列表数据节点
     * @return 文件名列表
     */
    private List<String> collectFileNames(com.fasterxml.jackson.databind.JsonNode records) {
        List<String> names = new java.util.ArrayList<>();
        records.forEach(node -> names.add(node.path("fileName").asText()));
        return names;
    }

    // ==================================================================
    // 元数据管理
    // ==================================================================

    @Test
    @DisplayName("文档详情、下载地址与删除应可用，删除同时清理存储对象与计数")
    void detailDownloadAndDelete() throws Exception {
        String token = login("admin", "123456");
        byte[] content = "待删除文档内容".getBytes(StandardCharsets.UTF_8);
        long documentId = uploadSimple(token, PRIVATE_KB_ID, "待删除.md", content);
        KbDocument document = documentMapper.selectById(documentId);
        long countBefore = docCount(PRIVATE_KB_ID);

        // 详情
        mockMvc.perform(get("/api/documents/" + documentId).header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.fileName").value("待删除.md"));

        // 下载地址
        String urlBody = mockMvc.perform(get("/api/documents/" + documentId + "/download-url")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String url = objectMapper.readTree(urlBody).path("data").asText();
        assertThat(url).contains(storageProperties.getBucket()).contains(document.getObjectKey());

        // 删除
        mockMvc.perform(delete("/api/documents/" + documentId).header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));

        assertThat(documentMapper.selectById(documentId)).isNull();
        assertThat(fileStorage.objectExists(document.getObjectKey())).isFalse();
        assertThat(docCount(PRIVATE_KB_ID)).isEqualTo(countBefore - 1);

        mockMvc.perform(get("/api/documents/" + documentId).header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(30003));
    }

    @Test
    @DisplayName("查询不存在的文档应返回 30003")
    void detailNotExistShouldFail() throws Exception {
        String token = login("admin", "123456");

        mockMvc.perform(get("/api/documents/99999999").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(30003));
    }

    @Test
    @DisplayName("向不存在的知识库上传应返回 30001")
    void uploadToNotExistKbShouldFail() throws Exception {
        String token = login("admin", "123456");

        mockMvc.perform(post("/api/documents/upload/check")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(checkBody(99999999L, "x.txt", 10, md5("x".getBytes(StandardCharsets.UTF_8)))))
                .andExpect(jsonPath("$.code").value(30001));
    }

    // ==================================================================
    // 测试辅助
    // ==================================================================

    /**
     * 直传文件并返回文档ID。
     *
     * @param token    令牌
     * @param kbId     知识库ID
     * @param fileName 文件名
     * @param content  内容
     * @return 文档ID
     * @throws Exception 请求失败
     */
    private long uploadSimple(String token, long kbId, String fileName, byte[] content) throws Exception {
        String body = mockMvc.perform(multipart("/api/documents/upload/simple")
                        .file(new MockMultipartFile("file", fileName, "application/octet-stream", content))
                        .param("kbId", String.valueOf(kbId))
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data").path("id").asLong();
    }

    /**
     * 发起分片上传任务并返回 uploadId。
     *
     * @param token    令牌
     * @param kbId     知识库ID
     * @param fileName 文件名
     * @param content  内容（用于算 MD5）
     * @return uploadId
     * @throws Exception 请求失败
     */
    private String createUploadTask(String token, long kbId, String fileName, byte[] content) throws Exception {
        String body = mockMvc.perform(post("/api/documents/upload/check")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(checkBody(kbId, fileName, content.length, md5(content))))
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data").path("uploadId").asText();
    }

    /**
     * 构造上传前检查请求体。
     *
     * @param kbId     知识库ID
     * @param fileName 文件名
     * @param fileSize 文件大小
     * @param fileMd5  MD5
     * @return JSON 字符串
     */
    private String checkBody(long kbId, String fileName, long fileSize, String fileMd5) {
        return "{\"kbId\":" + kbId + ",\"fileName\":\"" + fileName + "\",\"fileSize\":" + fileSize
                + ",\"fileMd5\":\"" + fileMd5 + "\"}";
    }

    /**
     * 查询知识库当前文档数。
     *
     * @param kbId 知识库ID
     * @return 文档数
     */
    /**
     * 【P2-07】文档计数改为"Redis 累加 + 定时差值落库"后，断言数据库值前先同步一轮，
     * 保证校验的是最终一致后的结果。
     */
    @org.springframework.beans.factory.annotation.Autowired
    private com.enterprise.kb.knowledgebase.service.DocCountSyncService docCountSyncService;

    private long docCount(long kbId) {
        docCountSyncService.syncOnce();
        KnowledgeBase kb = knowledgeBaseMapper.selectById(kbId);
        return kb.getDocCount() == null ? 0L : kb.getDocCount();
    }

    /**
     * 计算 MD5。
     *
     * @param content 内容
     * @return 32 位小写 MD5
     */
    private String md5(byte[] content) {
        return DigestUtils.md5DigestAsHex(content);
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
     * 创建并登录一个"知识库管理员"用户。
     *
     * <p>该用户拥有 doc:upload 功能权限，但不是私有知识库的成员，
     * 用于验证"功能权限通过、数据权限不通过"的场景。</p>
     *
     * @return JWT
     * @throws Exception 请求失败
     */
    private String loginAsKbManager() throws Exception {
        SysUser user = new SysUser();
        user.setUsername("it_kb_manager");
        user.setPassword(passwordEncoder.encode("123456"));
        user.setNickname("集成测试知识库管理员");
        user.setStatus(1);
        sysUserMapper.insert(user);

        SysUserRole relation = new SysUserRole();
        relation.setUserId(user.getId());
        relation.setRoleId(ROLE_KB_MANAGER_ID);
        sysUserRoleMapper.insert(relation);

        return login("it_kb_manager", "123456");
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
            System.out.println("[DocumentApiTest] 清理测试桶失败（忽略）：" + ex.getMessage());
        }
    }
}
