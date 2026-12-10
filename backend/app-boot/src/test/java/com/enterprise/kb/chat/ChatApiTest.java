package com.enterprise.kb.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.milvus.client.MilvusServiceClient;
import io.milvus.param.dml.DeleteParam;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import com.enterprise.kb.storage.ObjectStorageClient;
import com.enterprise.kb.storage.StorageProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 对话链路端到端集成测试（阶段8 主验收）。
 *
 * <p>覆盖用户能感知的全部行为：<b>多轮对话</b>（追问自动带上文）、
 * 会话 CRUD 与清空、<b>会话隔离</b>、检索缓存真的生效、查询日志落库。</p>
 *
 * <p>依赖：真实 MySQL / MinIO / Milvus（沿用既有测试桶与测试集合）
 * + <b>TestContainers 起真实 Redis</b>（会话、缓存、限流计数、查询日志都在 Redis 上，
 * 用替身测不出真实语义）。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.minio.bucket=kb-documents-test",
        "kb.milvus.collection-name=kb_chunk_test",
        "kb.agent.mode=local",
        // 限流阈值放大：本类要发几十次请求，限流本身由 RateLimitApiTest 专门验证
        "kb.ratelimit.user-limit=500",
        "kb.ratelimit.ip-limit=1000"
})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@org.junit.jupiter.api.Tag("integration")
class ChatApiTest {

    /**
     * Redis 容器。
     *
     * <p>刻意用<b>静态初始化块显式启动</b>，而不是 {@code @Container} 注解：
     * {@code @DynamicPropertySource} 会在 Spring 上下文创建时求值，
     * 而 {@code @Container} 的启动时机由 Testcontainers 扩展的回调顺序决定——
     * 两者一旦颠倒，就会在"取映射端口"时报
     * {@code Mapped port can only be obtained after the container is started}。
     * 静态初始化发生在类加载时，早于上述任何一步，顺序问题从根上消失。</p>
     */
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
            .withExposedPorts(6379);

    static {
        REDIS.start();
    }

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    private static final long KB_ID = 9401L;
    private static final long ADMIN_USER_ID = 1L;
    private static final int WAIT_TIMEOUT_SECONDS = 40;

    private static final String CONTRACT_DOC = "采购合同.txt";
    private static final String LEAVE_DOC = "请假制度.txt";

    private static final String CONTRACT_CONTENT = """
            # 采购合同

            第一条 本合同采购金额为人民币120000元，含税总价。
            第二条 交付期限为 2025-05-20 日前完成验收。
            """;

    private static final String LEAVE_CONTENT = """
            # 请假制度

            第一条 员工请事假需提前一天向直属主管申请，事假为无薪假。
            第二条 病假需提供医院证明，全年累计不超过 30 天。
            """;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private ObjectStorageClient storageClient;

    @Autowired
    private StorageProperties storageProperties;

    @Autowired
    private MilvusServiceClient milvusClient;

    @Autowired
    private com.enterprise.kb.vector.config.MilvusProperties milvusProperties;

    private final List<Long> fixtureDocumentIds = new ArrayList<>();

    @BeforeAll
    void prepareTestData() throws Exception {
        jdbcTemplate.update("DELETE FROM kb_chunk WHERE kb_id = ?", KB_ID);
        jdbcTemplate.update("DELETE FROM kb_document WHERE kb_id = ?", KB_ID);
        jdbcTemplate.update("DELETE FROM kb_member WHERE kb_id = ?", KB_ID);
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id = ?", KB_ID);
        jdbcTemplate.update("INSERT INTO kb_knowledge_base (id, name, description, owner_id, visibility, status) "
                + "VALUES (?, ?, ?, ?, ?, 1)", KB_ID, "对话测试库", "阶段8 测试专用", ADMIN_USER_ID, 0);
        cleanVectors();

        String adminToken = login("admin", "123456");
        uploadParseAndVectorize(adminToken, CONTRACT_DOC, CONTRACT_CONTENT);
        uploadParseAndVectorize(adminToken, LEAVE_DOC, LEAVE_CONTENT);
    }

    @AfterAll
    void tearDown() {
        cleanVectors();
        jdbcTemplate.update("DELETE FROM kb_chunk WHERE kb_id = ?", KB_ID);
        jdbcTemplate.update("DELETE FROM kb_document WHERE kb_id = ?", KB_ID);
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id = ?", KB_ID);
        wipeTestBucket();
    }

    // ==================================================================
    // 多轮对话（核心验收）
    // ==================================================================

    @Test
    @DisplayName("多轮对话：首轮自动建会话，追问自动拼接上一轮问题，历史完整落 Redis")
    void multiTurnConversationShouldCarryContext() throws Exception {
        String token = login("admin", "123456");

        // 第 1 轮：数量类问题 → 统计工具；不传 sessionId，应自动建会话
        JsonNode first = ask(token, "这个知识库里一共有多少篇文档？", null, List.of(KB_ID));
        String sessionId = first.path("sessionId").asText();
        assertThat(sessionId).isNotBlank();
        assertThat(toolNames(first)).contains("document_statistics");
        assertThat(first.path("answer").asText()).contains("2 篇文档");
        assertThat(first.path("contextUsed").asBoolean()).isFalse();

        // 第 2 轮：独立问题（不是追问）→ 不应拼接上文
        JsonNode second = ask(token, "员工请事假需要提前多久申请？", sessionId, List.of(KB_ID));
        assertThat(second.path("sessionId").asText()).isEqualTo(sessionId);
        assertThat(second.path("contextUsed").asBoolean())
                .as("独立问题不应被上一轮问题污染").isFalse();
        assertThat(second.path("effectiveQuery").asText()).isEqualTo("员工请事假需要提前多久申请？");
        assertThat(toolNames(second)).contains("vector_search");
        assertThat(second.path("citations").size()).isGreaterThan(0);

        // 第 3 轮：追问（短且含指代词）→ 应拼接上文
        JsonNode third = ask(token, "那病假呢", sessionId, List.of(KB_ID));
        assertThat(third.path("contextUsed").asBoolean()).as("追问应被识别").isTrue();
        assertThat(third.path("effectiveQuery").asText())
                .contains("上文：")
                .contains("当前问题：那病假呢");
        assertThat(third.path("contextMessages").asInt()).as("应带上会话上下文").isGreaterThan(0);
        assertThat(third.path("steps")).isNotEmpty();

        // 三轮共 6 条消息，且顺序为 问-答-问-答-问-答
        JsonNode messages = messages(token, sessionId);
        assertThat(messages).hasSize(6);
        assertThat(messages.get(0).path("role").asText()).isEqualTo("USER");
        assertThat(messages.get(1).path("role").asText()).isEqualTo("ASSISTANT");
        assertThat(messages.get(5).path("role").asText()).isEqualTo("ASSISTANT");
        // 第 1 轮走的是文档统计工具：它按设计只返回数值，因此不应有引用（有引用反而说明工具越权返回了正文）
        assertThat(messages.get(1).path("steps").size())
                .as("助手消息必须保留 Agent 轨迹，前端才能展示结论怎么来的").isGreaterThan(0);
        assertThat(messages.get(1).path("citations")).as("统计类回答不应带正文引用").isEmpty();
        // 第 2 轮（检索）与第 3 轮（追问后检索）都应带引用来源
        assertThat(messages.get(3).path("citations").size()).as("检索类回答必须带引用来源").isGreaterThan(0);
        assertThat(messages.get(5).path("citations").size()).isGreaterThan(0);
        assertThat(messages.get(5).path("steps").size()).isGreaterThan(0);
    }

    @Test
    @DisplayName("清空上下文后，追问不再拼接历史")
    void clearingMessagesShouldResetContext() throws Exception {
        String token = login("admin", "123456");
        String sessionId = ask(token, "年假有几天", null, List.of(KB_ID)).path("sessionId").asText();
        ask(token, "那事假呢", sessionId, List.of(KB_ID));

        mockMvc.perform(delete("/api/chat/sessions/" + sessionId + "/messages")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.messageCount").value(0));

        assertThat(messages(token, sessionId)).isEmpty();

        JsonNode afterClear = ask(token, "那病假呢", sessionId, List.of(KB_ID));
        assertThat(afterClear.path("contextUsed").asBoolean())
                .as("没有历史时不应拼接上下文").isFalse();
        assertThat(afterClear.path("effectiveQuery").asText()).isEqualTo("那病假呢");
    }

    // ==================================================================
    // 会话 CRUD 与隔离
    // ==================================================================

    @Test
    @DisplayName("会话 CRUD：创建、列表、详情、重命名、删除")
    void sessionCrudShouldWork() throws Exception {
        String token = login("admin", "123456");

        String created = mockMvc.perform(post("/api/chat/sessions")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"阶段8 冒烟会话\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.title").value("阶段8 冒烟会话"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String sessionId = objectMapper.readTree(created).path("data").path("id").asText();

        mockMvc.perform(get("/api/chat/sessions").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data[?(@.id=='" + sessionId + "')]").exists());

        mockMvc.perform(get("/api/chat/sessions/" + sessionId).header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.id").value(sessionId));

        mockMvc.perform(patch("/api/chat/sessions/" + sessionId)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"改名后的会话\"}"))
                .andExpect(jsonPath("$.data.title").value("改名后的会话"));

        mockMvc.perform(delete("/api/chat/sessions/" + sessionId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));
        mockMvc.perform(get("/api/chat/sessions/" + sessionId).header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(60001));
    }

    @Test
    @DisplayName("会话隔离：访问他人会话返回 60002，列表里也看不到")
    void sessionShouldBeIsolatedBetweenUsers() throws Exception {
        String adminToken = login("admin", "123456");
        String viewerToken = login("viewer", "123456");
        String sessionId = ask(adminToken, "年假有几天", null, List.of(KB_ID)).path("sessionId").asText();

        mockMvc.perform(get("/api/chat/sessions/" + sessionId)
                        .header("Authorization", "Bearer " + viewerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(60002));

        mockMvc.perform(get("/api/chat/sessions/" + sessionId + "/messages")
                        .header("Authorization", "Bearer " + viewerToken))
                .andExpect(jsonPath("$.code").value(60002));

        mockMvc.perform(delete("/api/chat/sessions/" + sessionId)
                        .header("Authorization", "Bearer " + viewerToken))
                .andExpect(jsonPath("$.code").value(60002));

        String listBody = mockMvc.perform(get("/api/chat/sessions")
                        .header("Authorization", "Bearer " + viewerToken))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(listBody).as("别人的会话不应出现在我的列表里").doesNotContain(sessionId);
    }

    @Test
    @DisplayName("不传 sessionId 时每次提问都会新建会话")
    void shouldCreateNewSessionWhenAbsent() throws Exception {
        String token = login("admin", "123456");

        String first = ask(token, "年假有几天", null, List.of(KB_ID)).path("sessionId").asText();
        String second = ask(token, "年假有几天", null, List.of(KB_ID)).path("sessionId").asText();

        assertThat(first).isNotEqualTo(second);
    }

    // ==================================================================
    // 缓存与查询日志
    // ==================================================================

    @Test
    @DisplayName("检索结果缓存真的生效：提问后 Redis 里出现检索缓存 key")
    void retrievalCacheShouldBeWiredIntoRealPath() throws Exception {
        String token = login("admin", "123456");
        redisTemplate.delete(Objects.requireNonNull(redisTemplate.keys("kb:cache:retrieval:*")));

        ask(token, "员工请事假需要提前多久申请？", null, List.of(KB_ID));

        Set<String> keys = redisTemplate.keys("kb:cache:retrieval:*");
        assertThat(keys)
                .as("缓存组件必须真的挂在检索链路上（@Primary 装饰生效），否则缓存形同虚设")
                .isNotEmpty();
        assertThat(keys).anyMatch(key -> key.startsWith("kb:cache:retrieval:") && !key.endsWith("generation"));
    }

    @Test
    @DisplayName("查询日志：本人可查自己的记录，运维统计需要管理权限")
    void queryLogShouldBeScopedToCurrentUser() throws Exception {
        String token = login("admin", "123456");
        ask(token, "年假有几天", null, List.of(KB_ID));

        String body = mockMvc.perform(get("/api/chat/query-logs?limit=10")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode entries = objectMapper.readTree(body).path("data");
        assertThat(entries.size()).isGreaterThan(0);
        assertThat(entries.get(0).path("source").asText()).isEqualTo("chat");
        assertThat(entries.get(0).path("sessionId").asText()).isNotBlank();

        mockMvc.perform(get("/api/chat/query-logs/overview")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.total").isNumber())
                .andExpect(jsonPath("$.data.bySource").exists());

        String viewerToken = login("viewer", "123456");
        mockMvc.perform(get("/api/chat/query-logs/overview")
                        .header("Authorization", "Bearer " + viewerToken))
                .andExpect(jsonPath("$.code").value(20002));
    }

    // ==================================================================
    // 参数与权限
    // ==================================================================

    @Test
    @DisplayName("空提问返回 10001；未登录返回 20001")
    void shouldValidateRequest() throws Exception {
        String token = login("admin", "123456");

        mockMvc.perform(post("/api/chat/ask")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001));

        mockMvc.perform(post("/api/chat/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"年假有几天\"}"))
                .andExpect(jsonPath("$.code").value(20001));
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    /**
     * 发起一次对话提问。
     *
     * @param token     令牌
     * @param query     问题
     * @param sessionId 会话ID（可为 null）
     * @param kbIds     限定知识库
     * @return data 节点
     * @throws Exception 请求失败
     */
    private JsonNode ask(String token, String query, String sessionId, List<Long> kbIds) throws Exception {
        StringBuilder payload = new StringBuilder("{\"query\":\"").append(query).append("\"");
        if (sessionId != null) {
            payload.append(",\"sessionId\":\"").append(sessionId).append("\"");
        }
        if (kbIds != null && !kbIds.isEmpty()) {
            payload.append(",\"kbIds\":[");
            for (int i = 0; i < kbIds.size(); i++) {
                payload.append(i > 0 ? "," : "").append(kbIds.get(i));
            }
            payload.append("]");
        }
        payload.append("}");

        String body = mockMvc.perform(post("/api/chat/ask")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data");
    }

    /**
     * 读取会话消息。
     *
     * @param token     令牌
     * @param sessionId 会话ID
     * @return 消息数组
     * @throws Exception 请求失败
     */
    private JsonNode messages(String token, String sessionId) throws Exception {
        String body = mockMvc.perform(get("/api/chat/sessions/" + sessionId + "/messages")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data");
    }

    /**
     * 提取回答里使用过的工具名。
     *
     * @param answer 回答节点
     * @return 工具名列表
     */
    private List<String> toolNames(JsonNode answer) {
        List<String> names = new ArrayList<>();
        answer.path("tools").forEach(node -> names.add(node.asText()));
        return names;
    }

    /**
     * 上传 → 解析 → 向量化。
     *
     * @param token    令牌
     * @param fileName 文件名
     * @param content  内容
     * @throws Exception 请求失败
     */
    private void uploadParseAndVectorize(String token, String fileName, String content) throws Exception {
        String body = mockMvc.perform(multipart("/api/documents/upload/simple")
                        .file(new MockMultipartFile("file", fileName, "text/plain",
                                content.getBytes(StandardCharsets.UTF_8)))
                        .param("kbId", String.valueOf(KB_ID))
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long documentId = objectMapper.readTree(body).path("data").path("id").asLong();
        fixtureDocumentIds.add(documentId);

        mockMvc.perform(post("/api/documents/" + documentId + "/parse")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));
        long deadline = System.currentTimeMillis() + WAIT_TIMEOUT_SECONDS * 1000L;
        while (System.currentTimeMillis() < deadline) {
            Integer status = jdbcTemplate.queryForObject(
                    "SELECT status FROM kb_document WHERE id = ?", Integer.class, documentId);
            if (status != null && (status == 2 || status == 3)) {
                assertThat(status).as("解析应成功").isEqualTo(2);
                break;
            }
            Thread.sleep(100L);
        }

        mockMvc.perform(post("/api/vector/documents/" + documentId + "/vectorize")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));
        while (System.currentTimeMillis() < deadline) {
            Integer pending = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM kb_chunk WHERE doc_id = ? AND vector_status = 0",
                    Integer.class, documentId);
            if (pending != null && pending == 0) {
                break;
            }
            Thread.sleep(100L);
        }
    }

    /**
     * 清理测试知识库的向量。
     */
    private void cleanVectors() {
        try {
            milvusClient.delete(DeleteParam.newBuilder()
                    .withCollectionName(milvusProperties.getCollectionName())
                    .withExpr("kb_id in [" + KB_ID + "]")
                    .build());
        } catch (Exception ex) {
            System.out.println("[ChatApiTest] 清理向量失败（忽略）：" + ex.getMessage());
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
            System.out.println("[ChatApiTest] 清理测试桶失败（忽略）：" + ex.getMessage());
        }
    }
}
