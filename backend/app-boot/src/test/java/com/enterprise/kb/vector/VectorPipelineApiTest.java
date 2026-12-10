package com.enterprise.kb.vector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.milvus.client.MilvusServiceClient;
import io.milvus.param.collection.FlushParam;
import io.milvus.param.dml.DeleteParam;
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
import org.springframework.test.web.servlet.MockMvc;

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
 * 向量化 + 检索全链路集成测试。
 *
 * <p><b>不加 {@code @Transactional}</b>：向量化与解析都是异步执行，
 * 异步线程用另一条连接，看不到测试事务里未提交的数据。
 * 数据用 JdbcTemplate 精确清理。</p>
 *
 * <p><b>用独立测试知识库</b>（9001 私有 / 9002 公开）而不是内置的 kb 1/2：
 * 检索结果受知识库范围影响，用专属知识库可以彻底隔离测试之间的相互干扰。</p>
 *
 * <p>本测试依赖真实 Milvus 与 MinIO（使用独立集合与测试桶）。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.minio.bucket=kb-documents-test",
        "kb.milvus.collection-name=kb_chunk_test"
})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@org.junit.jupiter.api.Tag("integration")
class VectorPipelineApiTest {

    private static final long PRIVATE_KB_ID = 9001L;
    private static final long PUBLIC_KB_ID = 9002L;
    private static final long ADMIN_USER_ID = 1L;
    private static final long VIEWER_USER_ID = 2L;
    private static final int WAIT_TIMEOUT_SECONDS = 40;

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
    private MilvusServiceClient milvusClient;

    @Autowired
    private com.enterprise.kb.vector.config.MilvusProperties milvusProperties;

    private final List<Long> createdDocumentIds = new ArrayList<>();

    @BeforeAll
    void prepareTestKnowledgeBases() {
        jdbcTemplate.update("DELETE FROM kb_member WHERE kb_id IN (?, ?)", PRIVATE_KB_ID, PUBLIC_KB_ID);
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id IN (?, ?)", PRIVATE_KB_ID, PUBLIC_KB_ID);
        jdbcTemplate.update("INSERT INTO kb_knowledge_base (id, name, description, owner_id, visibility, status) "
                + "VALUES (?, ?, ?, ?, ?, 1)",
                PRIVATE_KB_ID, "向量测试-私有库", "阶段5 测试专用", ADMIN_USER_ID, 0);
        jdbcTemplate.update("INSERT INTO kb_knowledge_base (id, name, description, owner_id, visibility, status) "
                + "VALUES (?, ?, ?, ?, ?, 1)",
                PUBLIC_KB_ID, "向量测试-公开库", "阶段5 测试专用", ADMIN_USER_ID, 1);
        cleanVectors();
    }

    @AfterAll
    void tearDown() {
        cleanVectors();
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id IN (?, ?)", PRIVATE_KB_ID, PUBLIC_KB_ID);
        wipeTestBucket();
    }

    @AfterEach
    void cleanUp() {
        for (Long documentId : createdDocumentIds) {
            jdbcTemplate.update("DELETE FROM kb_chunk WHERE doc_id = ?", documentId);
            jdbcTemplate.update("DELETE FROM kb_document WHERE id = ?", documentId);
        }
        createdDocumentIds.clear();
        cleanVectors();
        for (Long kbId : List.of(PRIVATE_KB_ID, PUBLIC_KB_ID)) {
            jdbcTemplate.update("UPDATE kb_knowledge_base SET doc_count = "
                    + "(SELECT COUNT(*) FROM kb_document WHERE kb_id = ? AND deleted = 0) WHERE id = ?", kbId, kbId);
        }
    }

    // ==================================================================
    // 全链路
    // ==================================================================

    @Test
    @DisplayName("全链路：上传 → 解析 → 向量化 → 检索可召回，且返回正文与偏移")
    void fullPipelineShouldMakeDocumentSearchable() throws Exception {
        String token = login("admin", "123456");
        long documentId = uploadAndParse(token, PRIVATE_KB_ID, "差旅制度.txt",
                "差旅费报销标准如下。\n\n市内交通费凭票据实报销，单次不超过一百元。\n\n住宿费按城市等级分档限额。");

        // 触发向量化
        mockMvc.perform(post("/api/vector/documents/" + documentId + "/vectorize")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.provider").value("hashing"))
                .andExpect(jsonPath("$.data.dimension").value(1024))
                .andExpect(jsonPath("$.data.accepted").value(org.hamcrest.Matchers.greaterThan(0)));

        waitUntilVectorized(documentId);

        String body = mockMvc.perform(post("/api/vector/search")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"差旅费报销标准\",\"kbIds\":[" + PRIVATE_KB_ID
                                + "],\"topK\":5,\"minScore\":0.1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.provider").value("hashing"))
                .andExpect(jsonPath("$.data.dimension").value(1024))
                .andExpect(jsonPath("$.data.hitCount").value(org.hamcrest.Matchers.greaterThan(0)))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        JsonNode data = objectMapper.readTree(body).path("data");
        JsonNode firstHit = data.path("hits").get(0);
        assertThat(firstHit.path("content").asText()).contains("差旅费报销标准");
        assertThat(firstHit.path("docName").asText()).isEqualTo("差旅制度.txt");
        assertThat(firstHit.path("kbName").asText()).isEqualTo("向量测试-私有库");
        assertThat((float) firstHit.path("score").asDouble()).isGreaterThan(0.1f);
        // 偏移用于溯源，必须存在且合法
        assertThat(firstHit.path("charEnd").asInt()).isGreaterThan(firstHit.path("charStart").asInt());
    }

    @Test
    @DisplayName("检索应只在指定知识库范围内进行")
    void searchShouldRespectKnowledgeBaseScope() throws Exception {
        String token = login("admin", "123456");
        long privateDoc = uploadParseAndVectorize(token, PRIVATE_KB_ID, "私有内容.txt",
                "苹果香蕉与橙子的采购清单说明。");
        long publicDoc = uploadParseAndVectorize(token, PUBLIC_KB_ID, "公开内容.txt",
                "苹果香蕉与橙子的采购清单说明。");

        JsonNode privateOnly = search(token, "苹果香蕉采购清单", List.of(PRIVATE_KB_ID));
        JsonNode publicOnly = search(token, "苹果香蕉采购清单", List.of(PUBLIC_KB_ID));

        assertThat(privateOnly.path("hitCount").asInt()).isGreaterThan(0);
        assertThat(publicOnly.path("hitCount").asInt()).isGreaterThan(0);
        assertThat(collectDocIds(privateOnly)).containsExactly(privateDoc);
        assertThat(collectDocIds(publicOnly)).containsExactly(publicDoc);
    }

    @Test
    @DisplayName("请求中出现无权访问的知识库ID时应被收窄，不会越权")
    void unauthorizedKbIdShouldBeNarrowed() throws Exception {
        String token = login("admin", "123456");
        uploadParseAndVectorize(token, PRIVATE_KB_ID, "收窄验证.txt", "用于验证检索范围收窄的内容。");

        JsonNode data = search(token, "验证检索范围收窄", List.of(PRIVATE_KB_ID, 99999999L));

        assertThat(data.path("searchedKbIds")).isNotNull();
        List<Long> searched = new ArrayList<>();
        data.path("searchedKbIds").forEach(node -> searched.add(node.asLong()));
        assertThat(searched).contains(PRIVATE_KB_ID).doesNotContain(99999999L);
    }

    @Test
    @DisplayName("只读用户可检索公开知识库，检索私有知识库时范围被收窄为空")
    void viewerScopeShouldBeLimitedToAccessibleKnowledgeBases() throws Exception {
        String adminToken = login("admin", "123456");
        uploadParseAndVectorize(adminToken, PRIVATE_KB_ID, "仅管理员可见.txt", "私有知识库中的机密内容。");
        uploadParseAndVectorize(adminToken, PUBLIC_KB_ID, "全员可见.txt", "公开知识库中的共享内容。");
        String viewerToken = login("viewer", "123456");

        // 只读用户有 kb:search 权限，但可见范围只有公开库
        JsonNode publicSearch = search(viewerToken, "公开知识库共享内容", null);
        assertThat(publicSearch.path("hitCount").asInt()).isGreaterThan(0);
        List<Long> searched = new ArrayList<>();
        publicSearch.path("searchedKbIds").forEach(node -> searched.add(node.asLong()));
        assertThat(searched).doesNotContain(PRIVATE_KB_ID);

        // 显式限定私有知识库时，范围求交后为空 => 返回空结果而不是越权数据
        JsonNode privateSearch = search(viewerToken, "私有知识库机密内容", List.of(PRIVATE_KB_ID));
        assertThat(privateSearch.path("hitCount").asInt()).isZero();
    }

    // ==================================================================
    // 向量回收（阶段5 强约束 R-8）
    // ==================================================================

    @Test
    @DisplayName("重新解析后旧向量必须被清理：切片ID已变，旧向量不得再被召回")
    void reParseShouldClearStaleVectors() throws Exception {
        String token = login("admin", "123456");
        long documentId = uploadParseAndVectorize(token, PRIVATE_KB_ID, "重解析.txt",
                "旧版本内容：季度考核指标说明。");

        assertThat(search(token, "季度考核指标说明", List.of(PRIVATE_KB_ID)).path("hitCount").asInt())
                .as("向量化后应能检索到").isGreaterThan(0);

        // 重新解析：切片被整批替换（雪花ID全变），旧向量已成孤儿
        triggerParseAndWait(documentId, token);

        // 向量清理是在「文档事务提交之后」执行的，与"状态变为成功"之间存在极短窗口，
        // 因此这里轮询等待而不是立即断言，避免偶发失败
        JsonNode afterReparse = waitUntilNoHits(token, "季度考核指标说明", List.of(PRIVATE_KB_ID));
        assertThat(afterReparse.path("hitCount").asInt())
                .as("重新解析后旧向量应被清理，新切片尚未向量化，因此搜不到任何结果")
                .isZero();

        // 再次向量化后应恢复可检索
        vectorizeAndWait(documentId, token);
        assertThat(search(token, "季度考核指标说明", List.of(PRIVATE_KB_ID)).path("hitCount").asInt())
                .as("重新向量化后应恢复可检索").isGreaterThan(0);
    }

    @Test
    @DisplayName("删除文档后其向量必须被清理")
    void deleteDocumentShouldClearVectors() throws Exception {
        String token = login("admin", "123456");
        long documentId = uploadParseAndVectorize(token, PRIVATE_KB_ID, "待删除.txt",
                "待删除文档的独特内容标识：紫罗兰色信封。");

        assertThat(search(token, "紫罗兰色信封", List.of(PRIVATE_KB_ID)).path("hitCount").asInt())
                .isGreaterThan(0);

        mockMvc.perform(delete("/api/documents/" + documentId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));
        // 注意：这里**不**把 id 从 createdDocumentIds 中移除。
        // 删除接口做的是逻辑删除，行仍在表里；保留 id 才能让 @AfterEach 物理清理掉它，
        // 否则测试反复运行会不断堆积软删记录（这一点在阶段4 已经踩过一次）

        // 删除接口的事务提交后即执行向量清理，但同样用轮询消除时序不确定性
        assertThat(waitUntilNoHits(token, "紫罗兰色信封", List.of(PRIVATE_KB_ID)).path("hitCount").asInt())
                .as("文档删除后其向量应被清理").isZero();
    }

    // ==================================================================
    // 权限与状态
    // ==================================================================

    @Test
    @DisplayName("只读用户没有 doc:parse，触发向量化应返回 20002")
    void viewerCannotTriggerVectorization() throws Exception {
        String adminToken = login("admin", "123456");
        long documentId = uploadAndParse(adminToken, PUBLIC_KB_ID, "权限验证.txt", "权限验证内容。");
        String viewerToken = login("viewer", "123456");

        mockMvc.perform(post("/api/vector/documents/" + documentId + "/vectorize")
                        .header("Authorization", "Bearer " + viewerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20002));
    }

    @Test
    @DisplayName("状态接口应返回 Embedding 实现、维度与切片计数")
    void statsShouldReportProviderAndCounts() throws Exception {
        String token = login("admin", "123456");
        long documentId = uploadParseAndVectorize(token, PRIVATE_KB_ID, "状态验证.txt", "状态接口验证内容。");

        mockMvc.perform(get("/api/vector/stats").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.provider").value("hashing"))
                .andExpect(jsonPath("$.data.dimension").value(1024))
                .andExpect(jsonPath("$.data.collection").value("kb_chunk_test"))
                .andExpect(jsonPath("$.data.totalChunks").value(org.hamcrest.Matchers.greaterThan(0)))
                .andExpect(jsonPath("$.data.vectorizedChunks").value(org.hamcrest.Matchers.greaterThan(0)));

        assertThat(finalVectorStatus(documentId)).containsOnly(1);
    }

    @Test
    @DisplayName("查询为空应返回 10001 参数错误")
    void blankQueryShouldBeRejected() throws Exception {
        String token = login("admin", "123456");

        mockMvc.perform(post("/api/vector/search")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001));
    }

    // ==================================================================
    // 测试辅助
    // ==================================================================

    /**
     * 发起检索并返回 data 节点。
     *
     * @param token 令牌
     * @param query 查询文本
     * @param kbIds 限定的知识库，可为 null
     * @return data 节点
     * @throws Exception 请求失败
     */
    private JsonNode search(String token, String query, List<Long> kbIds) throws Exception {
        StringBuilder payload = new StringBuilder("{\"query\":\"").append(query)
                .append("\",\"topK\":10,\"minScore\":0.05");
        if (kbIds != null && !kbIds.isEmpty()) {
            payload.append(",\"kbIds\":[");
            for (int i = 0; i < kbIds.size(); i++) {
                payload.append(i > 0 ? "," : "").append(kbIds.get(i));
            }
            payload.append("]");
        }
        payload.append("}");

        String body = mockMvc.perform(post("/api/vector/search")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data");
    }

    /**
     * 轮询检索直到不再有命中（用于验证"向量已被清理"）。
     *
     * <p>向量清理在文档事务提交后才执行，与"文档状态已更新"之间存在极短窗口，
     * 因此这类断言必须轮询而不能一次性判断，否则会偶发失败。</p>
     *
     * @param token 令牌
     * @param query 查询文本
     * @param kbIds 限定的知识库
     * @return 最后一次检索的 data 节点
     * @throws Exception 请求失败
     */
    private JsonNode waitUntilNoHits(String token, String query, List<Long> kbIds) throws Exception {
        long deadline = System.currentTimeMillis() + 15000L;
        JsonNode data = search(token, query, kbIds);
        while (data.path("hitCount").asInt() > 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(200L);
            data = search(token, query, kbIds);
        }
        return data;
    }

    /**
     * 提取命中结果中的文档ID。
     *
     * @param data 检索响应 data 节点
     * @return 文档ID列表
     */
    private List<Long> collectDocIds(JsonNode data) {
        List<Long> docIds = new ArrayList<>();
        data.path("hits").forEach(hit -> docIds.add(hit.path("docId").asLong()));
        return docIds.stream().distinct().toList();
    }

    /**
     * 上传 → 解析 → 向量化，返回文档ID。
     *
     * @param token    令牌
     * @param kbId     知识库ID
     * @param fileName 文件名
     * @param content  内容
     * @return 文档ID
     * @throws Exception 请求失败
     */
    private long uploadParseAndVectorize(String token, long kbId, String fileName, String content)
            throws Exception {
        long documentId = uploadAndParse(token, kbId, fileName, content);
        vectorizeAndWait(documentId, token);
        return documentId;
    }

    /**
     * 上传并触发解析，等待解析成功。
     *
     * @param token    令牌
     * @param kbId     知识库ID
     * @param fileName 文件名
     * @param content  内容
     * @return 文档ID
     * @throws Exception 请求失败
     */
    private long uploadAndParse(String token, long kbId, String fileName, String content) throws Exception {
        String body = mockMvc.perform(multipart("/api/documents/upload/simple")
                        .file(new MockMultipartFile("file", fileName, "text/plain",
                                content.getBytes(StandardCharsets.UTF_8)))
                        .param("kbId", String.valueOf(kbId))
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long documentId = objectMapper.readTree(body).path("data").path("id").asLong();
        createdDocumentIds.add(documentId);
        triggerParseAndWait(documentId, token);
        return documentId;
    }

    /**
     * 触发解析并等待结束。
     *
     * @param documentId 文档ID
     * @param token      令牌
     * @throws Exception 请求失败或超时
     */
    private void triggerParseAndWait(long documentId, String token) throws Exception {
        mockMvc.perform(post("/api/documents/" + documentId + "/parse")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));
        long deadline = System.currentTimeMillis() + WAIT_TIMEOUT_SECONDS * 1000L;
        while (System.currentTimeMillis() < deadline) {
            Integer status = jdbcTemplate.queryForObject(
                    "SELECT status FROM kb_document WHERE id = ?", Integer.class, documentId);
            if (status != null && (status == 2 || status == 3)) {
                assertThat(status).as("解析应成功").isEqualTo(2);
                return;
            }
            Thread.sleep(100L);
        }
        throw new AssertionError("等待解析完成超时");
    }

    /**
     * 触发向量化并等待全部切片处理完成。
     *
     * @param documentId 文档ID
     * @param token      令牌
     * @throws Exception 请求失败或超时
     */
    private void vectorizeAndWait(long documentId, String token) throws Exception {
        mockMvc.perform(post("/api/vector/documents/" + documentId + "/vectorize")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));
        waitUntilVectorized(documentId);
    }

    /**
     * 等待某文档的切片全部完成向量化（状态不再是"待向量化"）。
     *
     * @param documentId 文档ID
     * @throws InterruptedException 轮询被中断
     */
    private void waitUntilVectorized(long documentId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + WAIT_TIMEOUT_SECONDS * 1000L;
        while (System.currentTimeMillis() < deadline) {
            Integer pending = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM kb_chunk WHERE doc_id = ? AND vector_status = 0",
                    Integer.class, documentId);
            if (pending != null && pending == 0) {
                return;
            }
            Thread.sleep(100L);
        }
        throw new AssertionError("等待向量化完成超时 | documentId=" + documentId);
    }

    /**
     * 查询某文档全部切片的向量化状态。
     *
     * @param documentId 文档ID
     * @return 状态列表
     */
    private List<Integer> finalVectorStatus(long documentId) {
        return jdbcTemplate.queryForList(
                "SELECT vector_status FROM kb_chunk WHERE doc_id = ?", Integer.class, documentId);
    }

    /**
     * 清理测试知识库的向量。
     */
    private void cleanVectors() {
        try {
            // 不需要 flush：默认写入路径不 flush，删除在 STRONG 一致性下立即可见
            milvusClient.delete(DeleteParam.newBuilder()
                    .withCollectionName(milvusProperties.getCollectionName())
                    .withExpr("kb_id in [" + PRIVATE_KB_ID + "," + PUBLIC_KB_ID + "]")
                    .build());
        } catch (Exception ex) {
            System.out.println("[VectorPipelineApiTest] 清理向量失败（忽略）：" + ex.getMessage());
        }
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
     * 清空测试桶。
     */
    private void wipeTestBucket() {
        try {
            // 【P2-30】通过统一抽象层清理测试对象，业务/测试侧不再直接依赖 MinIO SDK
            for (String key : storageClient.listObjectKeys(null)) {
                storageClient.delete(key);
            }
        } catch (Exception ex) {
            System.out.println("[VectorPipelineApiTest] 清理测试桶失败（忽略）：" + ex.getMessage());
        }
    }
}
