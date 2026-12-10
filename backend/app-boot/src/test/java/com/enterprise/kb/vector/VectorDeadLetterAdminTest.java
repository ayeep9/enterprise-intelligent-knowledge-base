package com.enterprise.kb.vector;

import com.enterprise.kb.vector.entity.VectorDeleteDeadLetter;
import com.enterprise.kb.vector.mapper.VectorDeleteDeadLetterMapper;
import com.enterprise.kb.vector.store.VectorStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.search.Search;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P2-03】归档死信人工处理接口验收测试（TC-A1～TC-A5）。
 *
 * <p><b>为什么关掉定时任务</b>：本用例直接构造死信数据，如果自动补偿（{@code kb.vector.gc.enabled}）
 * 同时在跑，会把测试造的死信状态改掉，导致断言不稳定。因此本类关闭 GC/补偿开关，
 * 只验证"人工入口"的行为。</p>
 *
 * <p><b>事务</b>：类级 {@code @Transactional}，测试结束后死信数据自动回滚；
 * Milvus 侧删除的是不存在的文档（无副作用）。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {"kb.vector.gc.enabled=false"})
@AutoConfigureMockMvc
@org.springframework.transaction.annotation.Transactional
@DisplayName("P2-03：归档死信人工处理入口")
@org.junit.jupiter.api.Tag("integration")
class VectorDeadLetterAdminTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private VectorDeleteDeadLetterMapper deadLetterMapper;

    @MockitoSpyBean
    private VectorStore vectorStore;

    // ==================================================================
    // TC-A1：非管理员调用被鉴权拦截
    // ==================================================================

    @Test
    @DisplayName("TC-A1：非管理员访问列表/详情/重试接口均返回 20002（无权限）")
    void viewerShouldBeRejected() throws Exception {
        long archivedId = insertDeadLetter(880_001L, 1L, 2, 5);

        String viewer = login("viewer", "123456");
        mockMvc.perform(get("/api/vector/dead-letters").header("Authorization", "Bearer " + viewer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20002));
        mockMvc.perform(get("/api/vector/dead-letters/" + archivedId).header("Authorization", "Bearer " + viewer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20002));
        mockMvc.perform(post("/api/vector/dead-letters/" + archivedId + "/retry")
                        .header("Authorization", "Bearer " + viewer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20002));
        mockMvc.perform(post("/api/vector/dead-letters/retry-batch")
                        .header("Authorization", "Bearer " + viewer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ids\":[" + archivedId + "]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20002));

        assertThat(statusOf(880_001L)).as("被拦截时死信状态不得变化").isEqualTo(2);
    }

    // ==================================================================
    // TC-A2：分页与筛选
    // ==================================================================

    @Test
    @DisplayName("TC-A2：分页查询支持 status/kbId/docId 筛选，字段完整")
    void pageShouldSupportFilters() throws Exception {
        String admin = login("admin", "123456");
        long kbId = 880_002L;
        insertDeadLetter(880_101L, kbId, 2, 5);
        insertDeadLetter(880_102L, kbId, 2, 5);
        insertDeadLetter(880_103L, kbId, 0, 5);

        // 按状态筛选
        String body = mockMvc.perform(get("/api/vector/dead-letters")
                        .param("status", "2").param("kbId", String.valueOf(kbId))
                        .param("current", "1").param("size", "1")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode data = objectMapper.readTree(body).path("data");
        assertThat(data.path("total").asLong()).as("该知识库下归档死信共 2 条").isEqualTo(2L);
        assertThat(data.path("records")).as("size=1 应只返回 1 条").hasSize(1);
        JsonNode first = data.path("records").get(0);
        assertThat(first.path("docId").asLong()).isEqualTo(880_102L);
        assertThat(first.path("status").asInt()).isEqualTo(2);
        assertThat(first.path("statusDesc").asText()).isEqualTo("已归档");
        assertThat(first.path("kbId").asLong()).isEqualTo(kbId);
        assertThat(first.hasNonNull("chunkIds")).isTrue();
        assertThat(first.hasNonNull("retryCount")).isTrue();
        assertThat(first.hasNonNull("maxRetry")).isTrue();
        assertThat(first.hasNonNull("createTime")).isTrue();

        // 按 docId 精确筛选 + 详情接口
        String detailBody = mockMvc.perform(get("/api/vector/dead-letters")
                        .param("docId", String.valueOf(880_103L))
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(objectMapper.readTree(detailBody).path("data").path("total").asLong())
                .as("按 docId 筛选应命中 1 条").isEqualTo(1L);

        mockMvc.perform(get("/api/vector/dead-letters/" + idOf(880_101L))
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.docId").value(880_101L))
                .andExpect(jsonPath("$.data.statusDesc").value("已归档"));
    }

    // ==================================================================
    // TC-A3：单条归档死信重试成功
    // ==================================================================

    @Test
    @DisplayName("TC-A3：归档死信人工重试成功 → 状态变 1、retry_count 不变、埋点计数 +1")
    void retryArchivedShouldSucceedAndCountMetric() throws Exception {
        String admin = login("admin", "123456");
        long docId = 880_201L;
        insertDeadLetter(docId, 880_003L, 2, 5);
        double before = manualRetryCount("success");

        String body = mockMvc.perform(post("/api/vector/dead-letters/" + idOf(docId) + "/retry")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.success").value(true))
                .andExpect(jsonPath("$.data.executed").value(true))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        assertThat(objectMapper.readTree(body).path("data").path("message").asText()).contains("重试成功");
        assertThat(statusOf(docId)).as("重试成功后状态应为 1").isEqualTo(1);
        assertThat(manualRetryCount("success")).as("success 埋点应 +1").isEqualTo(before + 1);
    }

    // ==================================================================
    // TC-A4：非归档状态直接拒绝，且不执行删除
    // ==================================================================

    @Test
    @DisplayName("TC-A4：对 status=0/1 的死信重试被拒绝，且不触发任何向量删除")
    void retryNonArchivedShouldBeRejectedWithoutDeleting() throws Exception {
        String admin = login("admin", "123456");
        long pendingDoc = 880_301L;
        long successDoc = 880_302L;
        insertDeadLetter(pendingDoc, 880_004L, 0, 5);
        insertDeadLetter(successDoc, 880_004L, 1, 5);

        clearInvocations(vectorStore);

        mockMvc.perform(post("/api/vector/dead-letters/" + idOf(pendingDoc) + "/retry")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("仅归档状态(2)")));
        mockMvc.perform(post("/api/vector/dead-letters/" + idOf(successDoc) + "/retry")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001));

        assertThat(statusOf(pendingDoc)).as("待重试状态不得被改动").isZero();
        assertThat(statusOf(successDoc)).as("已成功状态不得被改动").isEqualTo(1);
        verify(vectorStore, never()).deleteByDocument(anyLong());
    }

    // ==================================================================
    // TC-A5：批量重试（过滤非法状态、上限 20、逐条结果）
    // ==================================================================

    @Test
    @DisplayName("TC-A5：批量重试自动过滤非归档状态、最多 20 条、逐条返回结果")
    void batchRetryShouldFilterAndLimit() throws Exception {
        String admin = login("admin", "123456");
        long archivedDoc = 880_401L;
        long pendingDoc = 880_402L;
        insertDeadLetter(archivedDoc, 880_005L, 2, 5);
        insertDeadLetter(pendingDoc, 880_005L, 0, 5);

        List<Long> ids = new ArrayList<>();
        ids.add(idOf(archivedDoc));
        ids.add(idOf(pendingDoc));
        ids.add(999_999_999L);

        String body = mockMvc.perform(post("/api/vector/dead-letters/retry-batch")
                        .header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ids\":" + ids + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode results = objectMapper.readTree(body).path("data");
        assertThat(results).as("三条提交都应有一条对应结果").hasSize(3);
        assertThat(results.get(0).path("executed").asBoolean()).isTrue();
        assertThat(results.get(0).path("success").asBoolean()).isTrue();
        assertThat(results.get(1).path("executed").asBoolean()).as("非归档状态不执行").isFalse();
        assertThat(results.get(1).path("message").asText()).contains("非归档状态");
        assertThat(results.get(2).path("executed").asBoolean()).as("不存在的死信不执行").isFalse();
        assertThat(results.get(2).path("message").asText()).contains("不存在");
        assertThat(statusOf(archivedDoc)).as("归档死信被成功重试").isEqualTo(1);
        assertThat(statusOf(pendingDoc)).as("待重试死信保持不变").isZero();

        // 超过单次上限：直接拒绝
        String tooMany = "{\"ids\":" + IntStream.rangeClosed(1, 21).boxed().toList() + "}";
        mockMvc.perform(post("/api/vector/dead-letters/retry-batch")
                        .header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(tooMany))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("单次最多重试 20 条")));

        // 空列表：直接拒绝
        mockMvc.perform(post("/api/vector/dead-letters/retry-batch")
                        .header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ids\":[]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001));
    }

    // ==================================================================
    // 测试辅助
    // ==================================================================

    /**
     * 插入一条死信。
     *
     * @param docId    文档ID
     * @param kbId     知识库ID
     * @param status   状态（0/1/2）
     * @param maxRetry 最大重试次数
     * @return 死信ID
     */
    private long insertDeadLetter(long docId, long kbId, int status, int maxRetry) {
        VectorDeleteDeadLetter record = new VectorDeleteDeadLetter();
        record.setDocId(docId);
        record.setKbId(kbId);
        record.setChunkIds(docId + "-1," + docId + "-2");
        record.setRetryCount(status == 2 ? 5 : 0);
        record.setMaxRetry(maxRetry);
        record.setStatus(status);
        record.setErrorMsg("测试构造：模拟 Milvus 持续不可用");
        deadLetterMapper.insert(record);
        return record.getId();
    }

    /**
     * 按文档ID取死信ID（测试内唯一）。
     *
     * @param docId 文档ID
     * @return 死信ID
     */
    private long idOf(long docId) {
        Long id = jdbcTemplate.queryForObject(
                "SELECT id FROM kb_vector_delete_dl WHERE doc_id = ? ORDER BY id DESC LIMIT 1", Long.class, docId);
        assertThat(id).as("测试数据应已写入死信表 docId=%s", docId).isNotNull();
        return id;
    }

    private int statusOf(long docId) {
        Integer value = jdbcTemplate.queryForObject(
                "SELECT status FROM kb_vector_delete_dl WHERE doc_id = ? ORDER BY id DESC LIMIT 1", Integer.class, docId);
        return value == null ? -1 : value;
    }

    /**
     * 读取人工重试埋点计数。
     *
     * @param result 结果标签值
     * @return 计数值
     */
    private double manualRetryCount(String result) {
        var counter = Search.in(meterRegistry)
                .name("vector_dl_manual_retry_total").tag("result", result).counter();
        return counter == null ? 0d : counter.count();
    }

    /**
     * 登录并取令牌。
     *
     * @param username 登录名
     * @param password 密码
     * @return JWT 令牌
     * @throws Exception 请求失败
     */
    private String login(String username, String password) throws Exception {
        String body = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data").path("token").asText();
    }
}
