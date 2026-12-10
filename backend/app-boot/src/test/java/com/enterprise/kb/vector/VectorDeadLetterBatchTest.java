package com.enterprise.kb.vector;

import com.enterprise.kb.vector.store.VectorStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P2-10】死信批量操作验收测试（TC-B1～TC-B5；TC-B6 回归由 P2-03 的用例覆盖）。
 *
 * <p><b>测试策略</b>：批量接口是"异步 + 任务轮询"，因此每个用例都先提交拿到 taskId，
 * 再轮询 {@code /batch/status/{taskId}} 直到 COMPLETED，最后校验任务汇总 + 死信表真实状态。</p>
 *
 * <p><b>失败注入</b>：TC-B1 用 {@code @MockitoSpyBean VectorStore} 让其中一个文档的向量删除失败，
 * 验证"部分成功部分失败"的汇总与失败明细（单条失败不中断批量任务）。</p>
 *
 * <p>测试数据由本类自建（直接插入死信表）并在结束时清理。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {"kb.vector.gc.enabled=false"})
@AutoConfigureMockMvc
@DisplayName("P2-10：死信批量操作")
@org.junit.jupiter.api.Tag("integration")
class VectorDeadLetterBatchTest {

    private static final long ID_BASE = 990_000L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoSpyBean
    private VectorStore vectorStore;

    // ==================================================================
    // TC-B1：批量重试（部分成功部分失败，汇总正确，失败明细保留）
    // ==================================================================

    @Test
    @DisplayName("TC-B1：批量重试归档死信，部分失败时汇总正确且失败明细保留")
    void batchRetryShouldAggregatePartialFailure() throws Exception {
        String token = loginAdmin();
        long docOkA = 990_101L;
        long docOkB = 990_102L;
        long docFail = 990_103L;
        List<Long> ids = new ArrayList<>(List.of(
                insertDeadLetter(docOkA, 1L, 2, 5),
                insertDeadLetter(docOkB, 1L, 2, 5),
                insertDeadLetter(docFail, 1L, 2, 5)));
        // 非归档记录：应被跳过（在同一个批量任务里）
        ids.add(insertDeadLetter(990_104L, 1L, 0, 5));

        try {
            // 注入失败：仅 docFail 的向量删除抛异常
            doThrow(new RuntimeException("模拟 Milvus 删除失败")).when(vectorStore).deleteByDocument(docFail);
            try {
                JsonNode started = objectMapper.readTree(postBatch(token, "/api/vector/dead-letters/batch/retry", ids));
                assertThat(started.path("code").asInt()).isZero();
                String taskId = started.path("data").path("taskId").asText();
                assertThat(started.path("data").path("total").asInt())
                        .as("提交 4 条（含 1 条非归档）").isEqualTo(4);

                JsonNode task = waitTask(token, taskId);
                assertThat(task.path("status").asText()).isEqualTo("COMPLETED");
                assertThat(task.path("success").asInt()).as("2 条成功").isEqualTo(2);
                assertThat(task.path("failed").asInt()).as("1 条失败").isEqualTo(1);
                assertThat(task.path("skipped").asInt()).as("1 条非归档被跳过").isEqualTo(1);
                assertThat(task.path("processed").asInt()).isEqualTo(4);
                assertThat(task.path("results").toString())
                        .as("失败明细应保留错误信息").contains("模拟 Milvus 删除失败");
                assertThat(task.path("results").toString())
                        .as("跳过原因应保留").contains("非归档状态");

                // 状态回写：成功→1；失败保留 2 且 retry_count+1
                assertThat(statusOf(docOkA)).isEqualTo(1);
                assertThat(statusOf(docOkB)).isEqualTo(1);
                assertThat(statusOf(docFail)).as("失败仍为归档状态，可再次人工重试").isEqualTo(2);
                assertThat(retryCountOf(docFail)).as("失败重试次数 +1（插入时为 0）").isEqualTo(1);
                assertThat(statusOf(990_104L)).as("非归档记录未被改动").isZero();
            } finally {
                doAnswer(invocation -> invocation.callRealMethod()).when(vectorStore).deleteByDocument(anyLong());
            }
        } finally {
            purge(ids);
        }
    }

    // ==================================================================
    // TC-B2：批量归档（混合状态，仅更新未归档，已归档跳过）
    // ==================================================================

    @Test
    @DisplayName("TC-B2：批量归档混合状态记录，仅未归档被更新，已归档跳过（幂等）")
    void batchArchiveShouldSkipArchived() throws Exception {
        String token = loginAdmin();
        long pending = insertDeadLetter(990_201L, 1L, 0, 1);
        long success = insertDeadLetter(990_202L, 1L, 1, 1);
        long archived = insertDeadLetter(990_203L, 1L, 2, 1);
        List<Long> ids = List.of(pending, success, archived);

        try {
            JsonNode started = objectMapper.readTree(postBatch(token, "/api/vector/dead-letters/batch/archive", ids));
            String taskId = started.path("data").path("taskId").asText();
            JsonNode task = waitTask(token, taskId);

            assertThat(task.path("success").asInt()).as("2 条被归档").isEqualTo(2);
            assertThat(task.path("skipped").asInt()).as("已归档的 1 条跳过").isEqualTo(1);
            assertThat(task.path("results").toString()).contains("已是归档状态");

            assertThat(statusOf(990_201L)).isEqualTo(2);
            assertThat(statusOf(990_202L)).isEqualTo(2);
            assertThat(statusOf(990_203L)).isEqualTo(2);

            // 幂等：再执行一次，全部跳过
            JsonNode again = objectMapper.readTree(postBatch(token, "/api/vector/dead-letters/batch/archive", ids));
            JsonNode taskAgain = waitTask(token, again.path("data").path("taskId").asText());
            assertThat(taskAgain.path("skipped").asInt()).as("重复执行为幂等跳过").isEqualTo(3);
            assertThat(taskAgain.path("success").asInt()).isZero();
        } finally {
            purge(ids);
        }
    }

    // ==================================================================
    // TC-B3：批量物理删除
    // ==================================================================

    @Test
    @DisplayName("TC-B3：批量物理删除死信记录，删除后库中无对应记录")
    void batchRemoveShouldPhysicallyDelete() throws Exception {
        String token = loginAdmin();
        long a = insertDeadLetter(990_301L, 1L, 2, 3);
        long b = insertDeadLetter(990_302L, 1L, 0, 3);
        List<Long> ids = List.of(a, b);

        try {
            JsonNode started = objectMapper.readTree(postBatch(token, "/api/vector/dead-letters/batch/remove", ids));
            JsonNode task = waitTask(token, started.path("data").path("taskId").asText());

            assertThat(task.path("success").asInt()).isEqualTo(2);
            assertThat(countRows(ids)).as("数据库中已无对应死信记录").isZero();
        } finally {
            purge(ids);
        }
    }

    // ==================================================================
    // TC-B4：超过单次上限被拒绝
    // ==================================================================

    @Test
    @DisplayName("TC-B4：超过单次最大条数（50）提交，接口返回参数错误并拒绝执行")
    void batchShouldRejectOverLimit() throws Exception {
        String token = loginAdmin();
        // 51 条（不落库也能触发上限校验，因为校验在任务创建前）
        List<Long> ids = LongStream.rangeClosed(1, 51).boxed().collect(Collectors.toList());

        String body = postBatch(token, "/api/vector/dead-letters/batch/archive", ids);
        JsonNode node = objectMapper.readTree(body);
        assertThat(node.path("code").asInt()).as("应返回参数错误 10001").isEqualTo(10001);
        assertThat(node.path("message").asText()).contains("单次批量操作最多 50 条");

        // 空列表同样拒绝
        JsonNode empty = objectMapper.readTree(postBatch(token, "/api/vector/dead-letters/batch/archive", List.of()));
        assertThat(empty.path("code").asInt()).isEqualTo(10001);
    }

    // ==================================================================
    // TC-B5：权限校验（无权限用户被拒绝）
    // ==================================================================

    @Test
    @DisplayName("TC-B5：无权限用户访问批量接口返回 20002；管理员可正常访问")
    void batchShouldRequireAuthority() throws Exception {
        String viewerToken = login("viewer", "123456");
        long id = insertDeadLetter(990_501L, 1L, 2, 1);
        List<Long> ids = List.of(id);
        try {
            for (String path : List.of("/api/vector/dead-letters/batch/retry",
                    "/api/vector/dead-letters/batch/archive",
                    "/api/vector/dead-letters/batch/remove")) {
                JsonNode node = objectMapper.readTree(postBatch(viewerToken, path, ids));
                assertThat(node.path("code").asInt())
                        .as("%s 应拒绝无权限用户", path).isEqualTo(20002);
            }
            // 任务状态查询也需要 vector:dl:list
            String statusBody = mockMvc.perform(get("/api/vector/dead-letters/batch/status/not-exists")
                            .header("Authorization", "Bearer " + viewerToken))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertThat(objectMapper.readTree(statusBody).path("code").asInt()).isEqualTo(20002);

            // 记录未被任何操作改动
            assertThat(statusOf(990_501L)).isEqualTo(2);
            assertThat(countRows(ids)).isEqualTo(1);
        } finally {
            purge(ids);
        }
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    private String postBatch(String token, String path, List<Long> ids) throws Exception {
        String body = ids.stream().map(String::valueOf).collect(Collectors.joining(","));
        return mockMvc.perform(post(path)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ids\":[" + body + "]}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private JsonNode waitTask(String token, String taskId) throws Exception {
        long deadline = System.currentTimeMillis() + 60_000L;
        JsonNode last = null;
        while (System.currentTimeMillis() < deadline) {
            String body = mockMvc.perform(get("/api/vector/dead-letters/batch/status/" + taskId)
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            last = objectMapper.readTree(body).path("data");
            if ("COMPLETED".equals(last.path("status").asText())) {
                return last;
            }
            Thread.sleep(150L);
        }
        throw new AssertionError("批量任务未在超时时间内完成：" + last);
    }

    private String loginAdmin() throws Exception {
        return login("admin", "123456");
    }

    private String login(String username, String password) throws Exception {
        String body = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data").path("token").asText();
    }

    /** 插入一条死信，返回其ID */
    private long insertDeadLetter(long docId, long kbId, int status, int maxRetry) {
        long id = ID_BASE + (docId % 1000);
        jdbcTemplate.update("DELETE FROM kb_vector_delete_dl WHERE id = ?", id);
        jdbcTemplate.update("INSERT INTO kb_vector_delete_dl "
                        + "(id, doc_id, kb_id, chunk_ids, retry_count, max_retry, status, error_msg, next_retry_time) "
                        + "VALUES (?, ?, ?, ?, 0, ?, ?, ?, NOW())",
                id, docId, kbId, "chunk-" + docId, maxRetry, status, "原始失败原因");
        return id;
    }

    private int statusOf(long docId) {
        Integer value = jdbcTemplate.queryForObject(
                "SELECT status FROM kb_vector_delete_dl WHERE doc_id = ?", Integer.class, docId);
        return value == null ? -1 : value;
    }

    private int retryCountOf(long docId) {
        Integer value = jdbcTemplate.queryForObject(
                "SELECT retry_count FROM kb_vector_delete_dl WHERE doc_id = ?", Integer.class, docId);
        return value == null ? -1 : value;
    }

    private int countRows(List<Long> ids) {
        if (ids.isEmpty()) {
            return 0;
        }
        String placeholders = ids.stream().map(id -> "?").collect(Collectors.joining(","));
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM kb_vector_delete_dl WHERE id IN (" + placeholders + ")",
                Integer.class, ids.toArray());
        return count == null ? 0 : count;
    }

    private void purge(List<Long> ids) {
        for (Long id : ids) {
            jdbcTemplate.update("DELETE FROM kb_vector_delete_dl WHERE id = ?", id);
        }
        // 兜底：按 docId 清理（insertDeadLetter 用到的固定 docId 段）
        jdbcTemplate.update("DELETE FROM kb_vector_delete_dl WHERE doc_id BETWEEN 990000 AND 991000");
    }

    /** 便于调试：任务字段抽样 */
    @SuppressWarnings("unused")
    private Map<String, Object> unused() {
        return Map.of();
    }
}
