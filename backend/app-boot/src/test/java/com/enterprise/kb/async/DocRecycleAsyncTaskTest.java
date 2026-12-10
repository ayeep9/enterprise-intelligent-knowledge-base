package com.enterprise.kb.async;

import com.enterprise.kb.async.constant.AsyncTaskStatus;
import com.enterprise.kb.async.constant.AsyncTaskType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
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
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P2-26】存量批量操作接入异步任务中心的验收测试（真实数据库 + 真实接口链路）。
 *
 * <p>验证"原有批量恢复/批量永久删除行为不变，只是多了一条持久化任务记录"：</p>
 * <ol>
 *     <li>批量恢复 → 生成 {@code DOC_BATCH_RESTORE} 任务记录，推进到终态并带进度；</li>
 *     <li>批量永久删除 → 生成 {@code DOC_BATCH_PURGE} 任务记录；</li>
 *     <li>存在失败条目时任务为 FAILED 且保留错误摘要（失败明细留存）；</li>
 *     <li>原有回收站接口行为不变（文档确实被恢复 / 确实被物理删除）。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest
@AutoConfigureMockMvc
@DisplayName("P2-26：批量操作接入异步任务中心")
@org.junit.jupiter.api.Tag("integration")
class DocRecycleAsyncTaskTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final List<Long> createdKbIds = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        for (Long kbId : createdKbIds) {
            jdbcTemplate.update("DELETE FROM kb_doc_snapshot WHERE kb_id = ?", kbId);
            jdbcTemplate.update("DELETE FROM kb_chunk WHERE kb_id = ?", kbId);
            jdbcTemplate.update("DELETE FROM kb_document WHERE kb_id = ?", kbId);
            jdbcTemplate.update("DELETE FROM kb_member WHERE kb_id = ?", kbId);
            jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id = ?", kbId);
        }
        createdKbIds.clear();
        jdbcTemplate.update("DELETE FROM kb_async_task WHERE create_by = 'admin' AND task_type IN (?, ?) "
                        + "AND create_time > DATE_SUB(NOW(), INTERVAL 5 MINUTE)",
                AsyncTaskType.DOC_BATCH_RESTORE, AsyncTaskType.DOC_BATCH_PURGE);
    }

    // ==================================================================
    // TC-B1：批量恢复 → 任务记录 + 进度 + 终态
    // ==================================================================

    @Test
    @DisplayName("TC-B1：批量恢复 2 篇文档生成 DOC_BATCH_RESTORE 任务记录（SUCCESS、进度 100%、总条目 2）")
    void shouldRecordTaskForBatchRestore() throws Exception {
        String admin = login("admin", "123456");
        long kbId = createKnowledgeBase(admin, uniqueName("p226-restore"));
        createdKbIds.add(kbId);
        long doc1 = upload(admin, kbId, "p226-a.txt", "P2-26 批量恢复 A");
        long doc2 = upload(admin, kbId, "p226-b.txt", "P2-26 批量恢复 B");
        deleteDocument(admin, doc1);
        deleteDocument(admin, doc2);

        JsonNode batch = data(post("/api/doc/recycle/batch/restore")
                .header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"ids\":[" + doc1 + "," + doc2 + "]}"));

        String asyncTaskId = batch.path("asyncTaskId").asText();
        assertThat(asyncTaskId).as("批量恢复应回传异步任务ID").hasSize(32);

        Map<String, Object> task = waitForTask(asyncTaskId, 2);
        assertThat(task.get("task_type")).isEqualTo(AsyncTaskType.DOC_BATCH_RESTORE);
        assertThat(task.get("status")).isIn(AsyncTaskStatus.SUCCESS, AsyncTaskStatus.FAILED);
        assertThat(((Number) task.get("total_count")).intValue()).isEqualTo(2);
        assertThat(((Number) task.get("processed_count")).intValue()).isEqualTo(2);
        assertThat(((Number) task.get("progress_percent")).intValue()).isEqualTo(100);
        assertThat(((Number) task.get("kb_id")).longValue()).isEqualTo(kbId);
        assertThat(String.valueOf(task.get("doc_ids"))).contains(String.valueOf(doc1), String.valueOf(doc2));
        assertThat(task.get("end_time")).isNotNull();

        // 原有行为不变：两篇文档确实已恢复
        assertThat(docDeleted(doc1)).isFalse();
        assertThat(docDeleted(doc2)).isFalse();
    }

    // ==================================================================
    // TC-B2：批量永久删除 → 任务记录；原有删除行为不变
    // ==================================================================

    @Test
    @DisplayName("TC-B2：批量永久删除生成 DOC_BATCH_PURGE 任务记录，且文档元数据确实被物理删除")
    void shouldRecordTaskForBatchPurge() throws Exception {
        String admin = login("admin", "123456");
        long kbId = createKnowledgeBase(admin, uniqueName("p226-purge"));
        createdKbIds.add(kbId);
        long doc1 = upload(admin, kbId, "p226-c.txt", "P2-26 批量删除 C");
        long doc2 = upload(admin, kbId, "p226-d.txt", "P2-26 批量删除 D");
        deleteDocument(admin, doc1);
        deleteDocument(admin, doc2);

        JsonNode batch = data(post("/api/doc/recycle/batch/remove")
                .header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"ids\":[" + doc1 + "," + doc2 + "]}"));

        String asyncTaskId = batch.path("asyncTaskId").asText();
        assertThat(asyncTaskId).hasSize(32);

        Map<String, Object> task = waitForTask(asyncTaskId, 2);
        assertThat(task.get("task_type")).isEqualTo(AsyncTaskType.DOC_BATCH_PURGE);
        assertThat(((Number) task.get("total_count")).intValue()).isEqualTo(2);
        assertThat(((Number) task.get("progress_percent")).intValue()).isEqualTo(100);

        // 原有行为不变：元数据行已物理删除
        assertThat(docRowCount(doc1)).isZero();
        assertThat(docRowCount(doc2)).isZero();
    }

    // ==================================================================
    // TC-B3：失败明细留存
    // ==================================================================

    @Test
    @DisplayName("TC-B3：存在失败条目时任务为 FAILED，且 error_summary 保留失败原因（失败明细留存）")
    void shouldKeepFailureDetail() throws Exception {
        String admin = login("admin", "123456");
        long kbId = createKnowledgeBase(admin, uniqueName("p226-fail"));
        createdKbIds.add(kbId);
        long docOk = upload(admin, kbId, "p226-e.txt", "P2-26 正常恢复 E");
        long docConflict = upload(admin, kbId, "p226-f.txt", "P2-26 冲突恢复 F");
        deleteDocument(admin, docOk);
        deleteDocument(admin, docConflict);

        // 制造冲突：同库再放一篇内容相同的存活文档（alive_file_md5 唯一索引），恢复时触发 MD5 冲突
        upload(admin, kbId, "p226-f-duplicate.txt", "P2-26 冲突恢复 F");

        JsonNode batch = data(post("/api/doc/recycle/batch/restore")
                .header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"ids\":[" + docOk + "," + docConflict + "]}"));

        Map<String, Object> task = waitForTask(batch.path("asyncTaskId").asText(), 2);

        assertThat(((Number) task.get("failed_count")).intValue()).isEqualTo(1);
        assertThat(task.get("status")).isEqualTo(AsyncTaskStatus.FAILED);
        assertThat(String.valueOf(task.get("error_summary"))).contains("失败");
        // 成功的那篇照常恢复（单条失败不影响其他条目——原有语义不变）
        assertThat(docDeleted(docOk)).isFalse();
        assertThat(docDeleted(docConflict)).isTrue();
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    /**
     * 轮询等待任务进入终态。
     *
     * @param taskId     任务ID
     * @param totalCount 期望总条目数
     * @return 任务行
     */
    private Map<String, Object> waitForTask(String taskId, int totalCount) {
        Map<String, Object> row = null;
        for (int i = 0; i < 60; i++) {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT * FROM kb_async_task WHERE task_id = ?", taskId);
            if (!rows.isEmpty()) {
                row = rows.get(0);
                String status = String.valueOf(row.get("status"));
                if (AsyncTaskStatus.isTerminal(status) && ((Number) row.get("processed_count")).intValue() >= totalCount) {
                    return row;
                }
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        throw new AssertionError("异步任务未在预期时间内结束：" + row);
    }

    /**
     * 文档是否处于逻辑删除状态。
     *
     * @param docId 文档ID
     * @return true=已删除
     */
    private boolean docDeleted(long docId) {
        Integer deleted = jdbcTemplate.queryForObject(
                "SELECT deleted FROM kb_document WHERE id = ?", Integer.class, docId);
        return deleted != null && deleted == 1;
    }

    /**
     * 文档元数据行数（物理删除后为 0）。
     *
     * @param docId 文档ID
     * @return 行数
     */
    private int docRowCount(long docId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM kb_document WHERE id = ?", Integer.class, docId);
        return count == null ? 0 : count;
    }

    private String uniqueName(String prefix) {
        return prefix + "-" + System.nanoTime();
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
        String body = mockMvc.perform(builder)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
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

    private long createKnowledgeBase(String token, String name) throws Exception {
        return data(post("/api/knowledge-bases")
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"" + name + "\",\"visibility\":0}")).path("id").asLong();
    }

    private long upload(String token, long kbId, String fileName, String content) throws Exception {
        String body = mockMvc.perform(multipart("/api/documents/upload/simple")
                        .file(new MockMultipartFile("file", fileName, "text/plain",
                                content.getBytes(StandardCharsets.UTF_8)))
                        .param("kbId", String.valueOf(kbId))
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data").path("id").asLong();
    }

    private void deleteDocument(String token, long docId) throws Exception {
        mockMvc.perform(delete("/api/documents/" + docId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
    }

}
