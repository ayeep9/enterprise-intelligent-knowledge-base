package com.enterprise.kb.rag;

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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P3-12】失败案例自动标签 + 标签筛选端到端集成测试。
 *
 * <p>与 {@link RagCaseLabelServiceTest}（Mockito 单测）分工：这里走真实 Spring 上下文 + 真实 MySQL，
 * 重点验证<b>只有集成才可能暴露</b>的三件事：</p>
 * <ol>
 *     <li><b>写入链路真实生效</b>：真发起一次空知识库检索，落库行的 {@code extra_json} 必须出现 {@code no_chunk_retrieved}
 *         （覆盖 resolver → codec → build 钩子 → 异步落库整条链）；</li>
 *     <li><b>SQL 筛选语义正确</b>：多标签勾选是<b>任一命中（OR）</b>而不是全部命中（AND）——
 *         这正是选用 {@code JSON_OVERLAPS} 而非 {@code JSON_CONTAINS} 的原因；</li>
 *     <li><b>脏数据不误命中</b>：{@code case_labels} 被写成标量字符串时必须靠 {@code JSON_TYPE(...) = 'ARRAY'} 挡掉，
 *         否则 {@code JSON_OVERLAPS} 对脏标量会返回 1，把无关案例错误地筛出来。</li>
 * </ol>
 *
 * <p>数据准备：除 TC-LI3 走真实检索外，其余用例直接播种历史/反馈两张表（本功能只读），
 * 统一使用本用例专属知识库 + 专属时间窗口，避免与其它 RAG 用例共享数据互相干扰。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.storage.bucket=kb-documents-test",
        "kb.rag.trace.enabled=false",
        "kb.rag.cache.enabled=true",
        "kb.rag.cache.key-prefix=kb:rag:cache:f12",
        "kb.rag.parallel.enabled=false"
})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("P3-12：失败案例标签（集成：自动打标 + 标签筛选 + 脏数据 + 导出）")
@org.junit.jupiter.api.Tag("integration")
class RagCaseLabelApiTest {

    /** 播种案例用知识库 */
    private static final long KB_SEED = 9981L;

    /** 真实检索用空知识库（无任何文档，用于触发 no_chunk_retrieved） */
    private static final long KB_EMPTY = 9982L;

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static final int WAIT_SECONDS = 40;

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    private long adminId;
    private long viewerId;
    private LocalDateTime windowStart;
    private String windowStartText;
    private String windowEndText;

    @BeforeAll
    void prepare() throws Exception {
        clean();
        adminId = userId("admin");
        viewerId = userId("viewer");
        windowStart = LocalDateTime.now().minusSeconds(2);
        windowStartText = windowStart.format(TIME_FORMAT);
        windowEndText = windowStart.plusSeconds(600).format(TIME_FORMAT);

        jdbcTemplate.update("INSERT INTO kb_knowledge_base (id, name, description, owner_id, visibility, status) "
                + "VALUES (?, 'P3-12标签案例库', 'P3-12', ?, 1, 1)", KB_SEED, adminId);
        jdbcTemplate.update("INSERT INTO kb_knowledge_base (id, name, description, owner_id, visibility, status) "
                + "VALUES (?, 'P3-12空库', 'P3-12', ?, 1, 1)", KB_EMPTY, adminId);

        // s1 无召回；s2 重排全过滤；s3 失败但无标签；s4 成功但点踩（派生 user_dislike）
        insertHistory(1L, "{\"case_labels\":[\"no_chunk_retrieved\"]}", "fail", "P312无召回样例", 10);
        insertHistory(2L, "{\"case_labels\":[\"rerank_all_filtered\"]}", "fail", "P312重排全过滤样例", 20);
        insertHistory(3L, null, "fail", "P312无标签失败样例", 30);
        insertHistory(4L, null, "success", "P312点踩样例", 40);
        // s5 脏数据：case_labels 是标量字符串（不应被 JSON_OVERLAPS 误命中）
        insertHistory(5L, "{\"case_labels\":\"no_chunk_retrieved\"}", "fail", "P312脏标量样例", 50);
        // s6 含已下线编码（读取时跳过，但案例本身必须仍能查出来）
        insertHistory(6L, "{\"case_labels\":[\"legacy_label\"]}", "fail", "P312未知编码样例", 60);

        insertFeedback(4L, 4L, "dislike", "召回不相关");
    }

    @AfterAll
    void tearDown() {
        clean();
    }

    // ==================================================================
    // 字典接口
    // ==================================================================

    @Test
    @DisplayName("TC-LI1：标签字典返回 5 项、只有 user_dislike 标记派生；无权限用户 20002")
    void labelDictionaryShouldBeExposed() throws Exception {
        String admin = login("admin", "123456");
        JsonNode list = data(get("/api/rag/failure-case/label/list")
                .header("Authorization", "Bearer " + admin));

        assertThat(list.isArray()).isTrue();
        assertThat(list.size()).as("5 条自动标签规则").isEqualTo(5);
        List<String> codes = new ArrayList<>();
        Set<String> derived = new LinkedHashSet<>();
        list.forEach(node -> {
            codes.add(node.path("code").asText());
            assertThat(node.path("label").asText()).isNotBlank();
            assertThat(node.path("description").asText()).isNotBlank();
            if (node.path("derived").asBoolean()) {
                derived.add(node.path("code").asText());
            }
        });
        assertThat(codes).containsExactly("no_chunk_retrieved", "rerank_all_filtered", "query_too_long",
                "kb_permission_deny", "user_dislike");
        assertThat(derived).as("只有点踩是读时派生、不落库").containsExactly("user_dislike");

        String viewer = login("viewer", "123456");
        mockMvc.perform(get("/api/rag/failure-case/label/list")
                        .header("Authorization", "Bearer " + viewer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20002));
    }

    @Test
    @DisplayName("TC-LI2：不支持的标签编码 → 10001（预览与导出都拒绝，不返回全量冒充分页/导出结果）")
    void unknownLabelShouldBeRejected() throws Exception {
        String admin = login("admin", "123456");
        mockMvc.perform(cases("/page", admin).param("labels", "__bad__")
                        .param("current", "1").param("size", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001));
        mockMvc.perform(cases("/export", admin).param("labels", "__bad__"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001));
    }

    // ==================================================================
    // 真实写入链路
    // ==================================================================

    @Test
    @DisplayName("TC-LI3：真实检索空知识库 → 落库 extra_json 自动带 no_chunk_retrieved，且监控接口能读到")
    void realEmptyKbQueryShouldBeLabeled() throws Exception {
        String admin = login("admin", "123456");
        String query = "P312空库探针" + System.nanoTime();
        mockMvc.perform(post("/api/rag/query")
                        .header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"" + query + "\",\"kbIds\":[" + KB_EMPTY
                                + "],\"topK\":5,\"minScore\":0.0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        String extraJson = awaitHistoryExtraJson(query);
        assertThat(extraJson).as("空库检索必须落库自动标签").isNotNull();
        assertThat(extraJson).contains("no_chunk_retrieved");
        assertThat(extraJson).doesNotContain("rerank_all_filtered");

        // 监控接口按标签筛同一条记录（状态 success 本不属于案例集合，故这里只验证落库链路；
        // 案例筛选的读路径由 TC-LI4 用 fail 播种行覆盖）
        Integer labeled = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM kb_rag_query_history WHERE query_text = ? "
                        + "AND JSON_OVERLAPS(extra_json->'$.case_labels', CAST('[\"no_chunk_retrieved\"]' AS JSON))",
                Integer.class, query);
        assertThat(labeled).as("落库标签可被 JSON_OVERLAPS 命中（与线上筛选同一表达式）").isEqualTo(1);
    }

    // ==================================================================
    // 标签筛选（含 OR 语义与脏数据守护）
    // ==================================================================

    @Test
    @DisplayName("TC-LI4：不传标签返回全部案例；单标签只返回命中行；标签列回填编码")
    void singleLabelShouldFilter() throws Exception {
        String admin = login("admin", "123456");

        JsonNode all = data(cases("/page", admin).param("current", "1").param("size", "50"));
        assertThat(all.path("total").asLong()).as("s1~s6 共 6 条案例").isEqualTo(6L);

        JsonNode hit = data(cases("/page", admin).param("labels", "no_chunk_retrieved")
                .param("current", "1").param("size", "50"));
        assertThat(hit.path("total").asLong())
                .as("只有 s1 命中；s5 是脏标量（JSON_TYPE 守护必须挡住）").isEqualTo(1L);
        JsonNode row = hit.path("records").get(0);
        assertThat(row.path("queryText").asText()).isEqualTo("P312无召回样例");
        assertThat(row.path("labels").isArray()).isTrue();
        assertThat(row.path("labels").get(0).asText()).isEqualTo("no_chunk_retrieved");
    }

    @Test
    @DisplayName("TC-LI5：多标签是 OR（任一命中）而不是 AND —— 两个标签返回两条不同行")
    void multiLabelsShouldBeUnion() throws Exception {
        String admin = login("admin", "123456");

        JsonNode union = data(cases("/page", admin)
                .param("labels", "no_chunk_retrieved", "rerank_all_filtered")
                .param("current", "1").param("size", "50"));

        assertThat(union.path("total").asLong())
                .as("OR 语义：s1 + s2 都必须返回（若是 AND 会得到 0 条）").isEqualTo(2L);
        List<String> queries = new ArrayList<>();
        union.path("records").forEach(node -> queries.add(node.path("queryText").asText()));
        assertThat(queries).containsExactlyInAnyOrder("P312无召回样例", "P312重排全过滤样例");
    }

    @Test
    @DisplayName("TC-LI6：点踩派生标签可筛选；返回行同时带 user_dislike（不落库也能读到）")
    void derivedDislikeShouldBeFilterable() throws Exception {
        String admin = login("admin", "123456");

        JsonNode hit = data(cases("/page", admin).param("labels", "user_dislike")
                .param("current", "1").param("size", "50"));

        assertThat(hit.path("total").asLong()).as("s4 因点踩进入案例集合").isEqualTo(1L);
        JsonNode row = hit.path("records").get(0);
        assertThat(row.path("queryText").asText()).isEqualTo("P312点踩样例");
        assertThat(row.path("status").asText()).isEqualTo("success");
        assertThat(row.path("labels").get(0).asText()).isEqualTo("user_dislike");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM kb_rag_query_history WHERE query_text = 'P312点踩样例' "
                        + "AND extra_json IS NOT NULL", Integer.class))
                .as("点踩标签绝不落库（可在点赞/取消点赞后立即失效）").isZero();
    }

    @Test
    @DisplayName("TC-LI7：未知编码的历史数据不影响列表返回（降级为空标签，不整页报错）")
    void legacyLabelShouldNotBreakList() throws Exception {
        String admin = login("admin", "123456");

        JsonNode page = data(cases("/page", admin).param("current", "1").param("size", "50"));

        JsonNode legacy = null;
        for (JsonNode node : page.path("records")) {
            if ("P312未知编码样例".equals(node.path("queryText").asText())) {
                legacy = node;
            }
        }
        assertThat(legacy).as("含已下线编码的案例仍必须能查出来").isNotNull();
        assertThat(legacy.path("labels").isArray()).isTrue();
        assertThat(legacy.path("labels").size()).as("未知编码被跳过").isZero();
    }

    @Test
    @DisplayName("TC-LI8：标签与状态条件叠加时取交集（标签命中但状态不符的不返回）")
    void labelsShouldCombineWithStatus() throws Exception {
        String admin = login("admin", "123456");

        JsonNode both = data(cases("/page", admin)
                .param("labels", "no_chunk_retrieved", "user_dislike")
                .param("status", "partial_fail")
                .param("current", "1").param("size", "50"));

        assertThat(both.path("total").asLong()).as("本窗口没有 partial_fail 行，交集应为 0").isZero();
    }

    // ==================================================================
    // 导出
    // ==================================================================

    @Test
    @DisplayName("TC-LI9：导出 CSV 含标签列，按标签筛选后导出的就是筛选结果")
    void exportShouldContainLabelColumn() throws Exception {
        String admin = login("admin", "123456");

        String csv = csvBody(cases("/export", admin).param("labels", "rerank_all_filtered"));

        assertThat(csv).startsWith("\uFEFF");
        assertThat(csv).contains("检索状态,标签,反馈类型");
        assertThat(csv).contains("P312重排全过滤样例");
        assertThat(csv).contains("rerank_all_filtered");
        assertThat(csv).as("被筛掉的案例不应出现在导出里").doesNotContain("P312无召回样例");
    }

    // ==================================================================
    // 测试辅助
    // ==================================================================

    /**
     * 构造失败案例请求（自动带本用例时间窗口 + 专属知识库，避免受其它用例播种数据干扰）。
     *
     * @param action 接口后缀（/page 或 /export）
     * @param token  令牌
     * @return 请求构造器
     */
    private MockHttpServletRequestBuilder cases(String action, String token) {
        return get("/api/rag/failure-case" + action)
                .param("startTime", windowStartText)
                .param("endTime", windowEndText)
                .param("kbIds", String.valueOf(KB_SEED))
                .header("Authorization", "Bearer " + token);
    }

    /**
     * 等待并取出某次检索落库的 extra_json。
     *
     * @param query 检索文本
     * @return extra_json；超时返回 null
     * @throws InterruptedException 中断
     */
    private String awaitHistoryExtraJson(String query) throws InterruptedException {
        long deadline = System.currentTimeMillis() + WAIT_SECONDS * 1000L;
        while (System.currentTimeMillis() < deadline) {
            List<String> rows = jdbcTemplate.queryForList(
                    "SELECT extra_json FROM kb_rag_query_history WHERE query_text = ?", String.class, query);
            if (!rows.isEmpty()) {
                return rows.get(0);
            }
            Thread.sleep(200L);
        }
        return null;
    }

    /**
     * 播种一条检索历史（带 extra_json）。
     *
     * @param seq        序号
     * @param extraJson  扩展字段JSON（可空）
     * @param status     状态
     * @param query      query
     * @param offsetSec  相对窗口起点的偏移秒数
     */
    private void insertHistory(long seq, String extraJson, String status, String query, long offsetSec) {
        jdbcTemplate.update("INSERT INTO kb_rag_query_history (id, user_id, kb_ids, query_text, top_k, "
                        + "min_score, search_mode, elapsed_ms, status, chunk_count, chunk_summary, extra_json, "
                        + "create_time) VALUES (?, ?, ?, ?, 5, 0.2, 'single', 120, ?, 0, NULL, ?, ?)",
                historyId(seq), adminId, "[" + KB_SEED + "]", query, status, extraJson,
                windowStart.plusSeconds(offsetSec));
    }

    /**
     * 播种一条反馈。
     *
     * @param seq        序号
     * @param historySeq 关联历史序号
     * @param type       类型
     * @param comment    评语
     */
    private void insertFeedback(long seq, long historySeq, String type, String comment) {
        jdbcTemplate.update("INSERT INTO kb_rag_query_feedback (id, query_history_id, user_id, feedback_type, "
                        + "feedback_comment, create_time, update_time) VALUES (?, ?, ?, ?, ?, ?, ?)",
                feedbackId(seq), historyId(historySeq), adminId, type, comment,
                windowStart.plusSeconds(1), windowStart.plusSeconds(1));
    }

    /**
     * 历史ID。
     *
     * @param seq 序号
     * @return ID
     */
    private long historyId(long seq) {
        return 7_510_000_000_000_000L + seq;
    }

    /**
     * 反馈ID。
     *
     * @param seq 序号
     * @return ID
     */
    private long feedbackId(long seq) {
        return 7_520_000_000_000_000L + seq;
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
     * 取 CSV 响应体（断言 content-type 与 200）。
     *
     * @param builder 请求构造器
     * @return CSV 文本
     * @throws Exception 请求异常
     */
    private String csvBody(MockHttpServletRequestBuilder builder) throws Exception {
        MvcResult result = mockMvc.perform(builder)
                .andExpect(status().isOk())
                .andReturn();
        assertThat(result.getResponse().getContentType()).contains("text/csv");
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    /**
     * 清理本用例播种的数据（按 ID 区段 + 专属知识库）。
     */
    private void clean() {
        jdbcTemplate.update("DELETE FROM kb_rag_query_feedback WHERE id >= ? AND id < ?",
                7_520_000_000_000_000L, 7_530_000_000_000_000L);
        jdbcTemplate.update("DELETE FROM kb_rag_query_history WHERE id >= ? AND id < ?",
                7_510_000_000_000_000L, 7_520_000_000_000_000L);
        jdbcTemplate.update("DELETE FROM kb_rag_query_history WHERE kb_ids = ?", "[" + KB_EMPTY + "]");
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id IN (?, ?)", KB_SEED, KB_EMPTY);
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
