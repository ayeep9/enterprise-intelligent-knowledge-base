package com.enterprise.kb.rag;

import com.enterprise.kb.storage.ObjectStorageClient;
import com.enterprise.kb.vector.config.MilvusProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.milvus.client.MilvusServiceClient;
import io.milvus.param.dml.DeleteParam;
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
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P3-09】检索结果反馈接口端到端集成测试。
 *
 * <p>覆盖需求指定三件事：<b>只能给自己的检索记录提交反馈</b>、<b>点赞点踩切换与评语</b>、
 * <b>管理员查看全部反馈且普通用户无权</b>；另覆盖唯一约束（一条记录一条反馈）、
 * 审计自动生成、详情接口的本人/管理员可见性、评语超长校验。</p>
 *
 * <p>与 P3-08 的集成用例同一约定：每条用例<b>自造数据</b>（历史落库是异步的，用轮询等待），
 * 断言范围收窄到专属测试知识库，用例之间没有执行顺序依赖。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.storage.bucket=kb-documents-test",
        "kb.rag.trace.enabled=false",
        "kb.rag.cache.enabled=true",
        "kb.rag.cache.key-prefix=kb:rag:cache:fb",
        "kb.rag.parallel.enabled=false"
})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("P3-09：检索反馈（集成：越权拦截 + 唯一反馈 + 管理员全量 + 审计）")
@org.junit.jupiter.api.Tag("integration")
class RagQueryFeedbackApiTest {

    /** 专属测试知识库（公开库：viewer 也能检索到） */
    private static final long KB_ID = 9992L;

    private static final int WAIT_SECONDS = 40;

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private ObjectStorageClient storageClient;
    @Autowired
    private MilvusServiceClient milvusClient;
    @Autowired
    private MilvusProperties milvusProperties;

    private String caseStartTime;

    private long adminId;
    private long viewerId;

    @BeforeAll
    void prepare() throws Exception {
        clean();
        jdbcTemplate.update("INSERT INTO kb_knowledge_base (id, name, description, owner_id, visibility, status) "
                + "VALUES (?, 'P3-09反馈测试库', 'P3-09', 1, 1, 1)", KB_ID);
        adminId = userId("admin");
        viewerId = userId("viewer");
        caseStartTime = LocalDateTime.now().minusSeconds(2).format(TIME_FORMAT);

        String admin = login("admin", "123456");
        String body = mockMvc.perform(multipart("/api/documents/upload/simple")
                        .file(new MockMultipartFile("file", "p309-年假制度.txt", "text/plain",
                                "# 年假管理制度\n\n第一条 入职满一年可享受五天带薪年假。\n"
                                        .getBytes(StandardCharsets.UTF_8)))
                        .param("kbId", String.valueOf(KB_ID))
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long docId = objectMapper.readTree(body).path("data").path("id").asLong();

        mockMvc.perform(post("/api/documents/" + docId + "/parse").header("Authorization", "Bearer " + admin))
                .andExpect(jsonPath("$.code").value(0));
        long deadline = System.currentTimeMillis() + WAIT_SECONDS * 1000L;
        while (System.currentTimeMillis() < deadline) {
            Integer st = jdbcTemplate.queryForObject("SELECT status FROM kb_document WHERE id = ?",
                    Integer.class, docId);
            if (st != null && st == 2) {
                break;
            }
            Thread.sleep(200L);
        }
        mockMvc.perform(post("/api/vector/documents/" + docId + "/vectorize")
                .header("Authorization", "Bearer " + admin));
        while (System.currentTimeMillis() < deadline) {
            Integer pending = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM kb_chunk WHERE doc_id = ? AND vector_status = 0", Integer.class, docId);
            if (pending != null && pending == 0) {
                Thread.sleep(200L);
                break;
            }
            Thread.sleep(200L);
        }
    }

    @AfterAll
    void tearDown() {
        clean();
        try {
            for (String key : storageClient.listObjectKeys(null)) {
                storageClient.delete(key);
            }
        } catch (Exception ignored) {
            // 忽略清理异常
        }
    }

    // ==================================================================
    // 越权
    // ==================================================================

    @Test
    @DisplayName("TC-FI1：只能给自己的检索记录提交反馈 —— 对他人的记录返回 30020 且不落库")
    void submitToOthersHistoryShouldBeRejected() throws Exception {
        String admin = login("admin", "123456");
        String viewer = login("viewer", "123456");
        long adminHistoryId = createHistoryRecord(admin, adminId, "年假有几天");

        mockMvc.perform(submit(viewer, adminHistoryId, "like", null))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(30020));

        assertThat(feedbackCount(adminHistoryId)).as("越权提交不应产生任何反馈记录").isZero();
    }

    // ==================================================================
    // 提交 / 切换 / 唯一性
    // ==================================================================

    @Test
    @DisplayName("TC-FI2：点赞 → 点踩切换并提交评语；一条检索记录始终只有一条反馈")
    void likeThenDislikeShouldOverwriteAndKeepSingleRow() throws Exception {
        String viewer = login("viewer", "123456");
        long historyId = createHistoryRecord(viewer, viewerId, "年假制度是什么");

        // ① 点赞（无评语）
        JsonNode like = data(submit(viewer, historyId, "like", null));
        assertThat(like.path("feedbackType").asText()).isEqualTo("like");
        assertThat(like.path("feedbackComment").isNull() || like.path("feedbackComment").isMissingNode()).isTrue();

        // ② 回显：详情弹窗用同一个接口
        JsonNode mine = data(get("/api/rag/feedback/" + historyId).header("Authorization", "Bearer " + viewer));
        assertThat(mine.path("feedbackType").asText()).isEqualTo("like");

        // ③ 切换为点踩 + 评语（覆盖，不新增记录）
        JsonNode dislike = data(submit(viewer, historyId, "dislike", "召回内容与问题无关"));
        assertThat(dislike.path("feedbackType").asText()).isEqualTo("dislike");
        assertThat(dislike.path("feedbackComment").asText()).isEqualTo("召回内容与问题无关");

        JsonNode afterSwitch = data(get("/api/rag/feedback/" + historyId)
                .header("Authorization", "Bearer " + viewer));
        assertThat(afterSwitch.path("feedbackType").asText()).isEqualTo("dislike");
        assertThat(afterSwitch.path("feedbackComment").asText()).isEqualTo("召回内容与问题无关");
        assertThat(feedbackCount(historyId)).as("唯一约束：一条检索记录只有一条反馈").isEqualTo(1);
    }

    @Test
    @DisplayName("TC-FI3：评语超过 500 字符被参数校验拦截（10001）")
    void oversizedCommentShouldBeRejected() throws Exception {
        String viewer = login("viewer", "123456");
        long historyId = createHistoryRecord(viewer, viewerId, "年假可以休几天");
        String tooLong = "错".repeat(600);

        mockMvc.perform(post("/api/rag/feedback/submit")
                        .header("Authorization", "Bearer " + viewer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"queryHistoryId\":" + historyId + ",\"feedbackType\":\"dislike\","
                                + "\"feedbackComment\":\"" + tooLong + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001));
        assertThat(feedbackCount(historyId)).isZero();
    }

    // ==================================================================
    // 管理端
    // ==================================================================

    @Test
    @DisplayName("TC-FI4：管理员可分页查看全量反馈；普通用户访问返回 20002")
    void adminPageShouldListAllFeedbacks() throws Exception {
        String admin = login("admin", "123456");
        String viewer = login("viewer", "123456");
        long historyId = createHistoryRecord(viewer, viewerId, "年假申请流程");
        data(submit(viewer, historyId, "dislike", "缺少关键条款"));

        // 普通用户无权
        mockMvc.perform(get("/api/rag/feedback/page")
                        .param("current", "1").param("size", "10")
                        .header("Authorization", "Bearer " + viewer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20002));

        // 管理员可见（按反馈类型筛选命中该条）
        JsonNode page = data(get("/api/rag/feedback/page")
                .param("feedbackType", "dislike")
                .param("current", "1").param("size", "100")
                .header("Authorization", "Bearer " + admin));
        JsonNode records = page.path("records");
        boolean found = false;
        for (JsonNode node : records) {
            if (node.path("queryHistoryId").asLong() == historyId) {
                found = true;
                assertThat(node.path("userId").asLong()).isEqualTo(viewerId);
                assertThat(node.path("queryText").asText()).isEqualTo("年假申请流程");
                assertThat(node.path("feedbackComment").asText()).isEqualTo("缺少关键条款");
            }
        }
        assertThat(found).as("管理员应能在全量反馈里看到刚提交的那条").isTrue();
    }

    // ==================================================================
    // 详情（供反馈列表跳转检索历史）
    // ==================================================================

    @Test
    @DisplayName("TC-FI5：详情接口 —— 本人可读；他人记录仅管理员可读")
    void historyDetailShouldRespectOwnerOrAdmin() throws Exception {
        String admin = login("admin", "123456");
        String viewer = login("viewer", "123456");
        long viewerHistoryId = createHistoryRecord(viewer, viewerId, "年假有多少天");
        data(submit(viewer, viewerHistoryId, "like", null));

        // 本人读自己的：带出检索历史 + 反馈
        JsonNode own = data(get("/api/rag/feedback/history/" + viewerHistoryId)
                .header("Authorization", "Bearer " + viewer));
        assertThat(own.path("history").path("id").asLong()).isEqualTo(viewerHistoryId);
        assertThat(own.path("feedback").path("feedbackType").asText()).isEqualTo("like");

        // 管理员读他人的：允许（与"管理员可查看全部用户检索历史"一致）
        JsonNode adminView = data(get("/api/rag/feedback/history/" + viewerHistoryId)
                .header("Authorization", "Bearer " + admin));
        assertThat(adminView.path("history").path("userId").asLong()).isEqualTo(viewerId);

        // 普通用户读他人的：30020
        long adminHistoryId = createHistoryRecord(admin, adminId, "年假规则说明");
        mockMvc.perform(get("/api/rag/feedback/history/" + adminHistoryId)
                        .header("Authorization", "Bearer " + viewer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(30020));
    }

    // ==================================================================
    // 审计
    // ==================================================================

    @Test
    @DisplayName("TC-FI6：反馈提交自动生成审计日志（module=RETRIEVAL，含操作人）")
    void submitShouldWriteAuditLog() throws Exception {
        String viewer = login("viewer", "123456");
        long historyId = createHistoryRecord(viewer, viewerId, "年假与事假区别");
        data(submit(viewer, historyId, "like", null));

        long deadline = System.currentTimeMillis() + WAIT_SECONDS * 1000L;
        Integer count = 0;
        while (System.currentTimeMillis() < deadline) {
            count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(1) FROM sys_operation_audit_log "
                            + "WHERE action = 'RAG_FEEDBACK_SUBMIT' AND module = 'RETRIEVAL' AND operator_id = ? "
                            + "AND operate_time >= ?",
                    Integer.class, viewerId, LocalDateTime.parse(caseStartTime, TIME_FORMAT));
            if (count != null && count > 0) {
                break;
            }
            Thread.sleep(200L);
        }
        assertThat(count).as("反馈提交应自动写审计").isGreaterThan(0);
    }

    // ==================================================================
    // 测试辅助
    // ==================================================================

    /**
     * 构造反馈提交请求。
     *
     * @param token     令牌
     * @param historyId 检索历史ID
     * @param type      反馈类型
     * @param comment   评语（可空）
     * @return 请求构造器
     */
    private MockHttpServletRequestBuilder submit(String token, long historyId, String type, String comment) {
        String body = "{\"queryHistoryId\":" + historyId + ",\"feedbackType\":\"" + type + "\""
                + (comment == null ? "" : ",\"feedbackComment\":\"" + comment + "\"") + "}";
        return post("/api/rag/feedback/submit")
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
    }

    /**
     * 造一条检索历史（发起检索 + 轮询等待异步落库），返回历史ID。
     *
     * @param token  令牌
     * @param userId 用户ID
     * @param query  查询
     * @return 历史ID
     * @throws Exception 请求异常或超时
     */
    private long createHistoryRecord(String token, long userId, String query) throws Exception {
        Long before = newestHistoryId(userId);
        mockMvc.perform(post("/api/rag/query")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"" + query + "\",\"kbIds\":[" + KB_ID
                                + "],\"topK\":5,\"minScore\":0.0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
        long deadline = System.currentTimeMillis() + WAIT_SECONDS * 1000L;
        while (System.currentTimeMillis() < deadline) {
            Long now = newestHistoryId(userId);
            if (now != null && !now.equals(before)) {
                return now;
            }
            Thread.sleep(200L);
        }
        throw new AssertionError("等待检索历史异步落库超时 | userId=" + userId);
    }

    /**
     * 某用户在专属测试知识库上最新的检索历史ID（直接查库，不受接口权限影响）。
     *
     * @param userId 用户ID
     * @return 历史ID；没有则 null
     */
    private Long newestHistoryId(long userId) {
        List<Long> ids = jdbcTemplate.queryForList(
                "SELECT id FROM kb_rag_query_history WHERE user_id = ? AND kb_ids = ? "
                        + "ORDER BY create_time DESC, id DESC LIMIT 1",
                Long.class, userId, "[" + KB_ID + "]");
        return ids.isEmpty() ? null : ids.get(0);
    }

    /**
     * 某条检索历史下的反馈条数。
     *
     * @param historyId 历史ID
     * @return 条数
     */
    private int feedbackCount(long historyId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM kb_rag_query_feedback WHERE query_history_id = ?", Integer.class, historyId);
        return count == null ? 0 : count;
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
     * 清理测试数据（反馈 + 历史 + 关系库 + 向量库）。
     */
    private void clean() {
        try {
            milvusClient.delete(DeleteParam.newBuilder().withCollectionName(milvusProperties.getCollectionName())
                    .withExpr("kb_id in [" + KB_ID + "]").build());
        } catch (Exception ignored) {
            // 忽略清理异常
        }
        jdbcTemplate.update("DELETE FROM kb_rag_query_feedback WHERE query_history_id IN "
                + "(SELECT id FROM kb_rag_query_history WHERE kb_ids = ?)", "[" + KB_ID + "]");
        jdbcTemplate.update("DELETE FROM kb_rag_query_history WHERE kb_ids = ?", "[" + KB_ID + "]");
        jdbcTemplate.update("DELETE FROM kb_chunk WHERE kb_id = ?", KB_ID);
        jdbcTemplate.update("DELETE FROM kb_document WHERE kb_id = ?", KB_ID);
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id = ?", KB_ID);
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
