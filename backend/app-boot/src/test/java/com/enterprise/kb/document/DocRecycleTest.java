package com.enterprise.kb.document;

import com.enterprise.kb.knowledgebase.store.DocCountRedisStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P2-13】文档回收站验收测试（TC-DR1～TC-DR5；TC-DR6 回归由 P2-07/08/09/12 用例覆盖）。
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.vector.gc.enabled=false",
        "kb.doc-count.sync-enabled=false",
        "kb.count.recalc.batch-size=1",
        "kb.count.recalc.batch-sleep-ms=10"
})
@AutoConfigureMockMvc
@DisplayName("P2-13：文档回收站")
@org.junit.jupiter.api.Tag("integration")
class DocRecycleTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DocCountRedisStore docCountRedisStore;

    // ==================================================================
    // TC-DR1：删除 → 回收站 → 单条恢复 → 文档回列表 + 计数三方对齐
    // ==================================================================

    @Test
    @DisplayName("TC-DR1：文档删除后进入回收站，恢复后回到正常列表且知识库计数三方对齐")
    void restoreShouldBringBackDocumentAndAlignCount() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, uniqueName("TC-DR1"));
        try {
            long docId = upload(token, kbId, "dr1.txt", "TC-DR1 内容");
            deleteDocument(token, docId);
            assertThat(docDeleted(docId)).isTrue();

            // 回收站可见 + 字段
            JsonNode item = findById(listRecycle(token, kbId, null), docId);
            assertThat(item).as("删除后应出现在文档回收站").isNotNull();
            assertThat(item.path("fileName").asText()).contains("dr1");
            assertThat(item.path("fileMd5").asText()).isNotEmpty();
            assertThat(item.path("kbName").asText()).contains("TC-DR1");
            assertThat(item.path("updateTime").isNull()).as("删除时间（update_time）应有值").isFalse();

            // 弄脏计数：验证恢复后自动重算
            jdbcTemplate.update("UPDATE kb_knowledge_base SET doc_count = 777 WHERE id = ?", kbId);
            docCountRedisStore.overwrite(kbId, 666);

            String body = mockMvc.perform(post("/api/doc/recycle/" + docId + "/restore")
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andExpect(jsonPath("$.data.success").value(1))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertThat(body).as("结果应说明已恢复并校正计数").contains("已恢复");

            assertThat(docDeleted(docId)).as("文档已回到正常状态").isFalse();
            assertThat(findById(listRecycle(token, kbId, null), docId)).as("回收站不再出现").isNull();
            assertThat(aliveDocIds(token, kbId)).as("正常文档列表包含该文档").contains(docId);

            // 三方对齐
            assertThat(aliveDocCount(kbId)).isEqualTo(1);
            assertThat(dbDocCount(kbId)).as("知识库计数被重算校正").isEqualTo(1);
            assertThat(docCountRedisStore.current(kbId)).as("Redis 计数被校正").contains(1L);
        } finally {
            purge(kbId);
        }
    }

    // ==================================================================
    // TC-DR2：批量恢复，部分失败（MD5 冲突）不影响其余
    // ==================================================================

    @Test
    @DisplayName("TC-DR2：批量恢复部分成功部分失败（MD5 冲突），失败不影响其余文档")
    void batchRestoreShouldTolerateFailure() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, uniqueName("TC-DR2"));
        try {
            // 冲突场景：上传 A(md5=X) → 删除 A → 再上传同内容 B（此时 B 存活且 md5=X）→ 恢复 A 必然冲突
            long docConflict = upload(token, kbId, "dr2-conflict.txt", "TC-DR2 相同内容");
            deleteDocument(token, docConflict);
            long docB = upload(token, kbId, "dr2-b.txt", "TC-DR2 相同内容");

            long docOk1 = upload(token, kbId, "dr2-ok1.txt", "TC-DR2 OK1");
            long docOk2 = upload(token, kbId, "dr2-ok2.txt", "TC-DR2 OK2");
            deleteDocument(token, docOk1);
            deleteDocument(token, docOk2);

            String ids = List.of(docConflict, docOk1, docOk2).stream()
                    .map(String::valueOf).collect(Collectors.joining(","));
            String body = mockMvc.perform(post("/api/doc/recycle/batch/restore")
                            .header("Authorization", "Bearer " + token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"ids\":[" + ids + "]}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            JsonNode task = waitTask(token, objectMapper.readTree(body).path("data").path("taskId").asText());
            assertThat(task.path("success").asInt()).as("两个正常文档恢复成功").isEqualTo(2);
            assertThat(task.path("failed").asInt()).as("MD5 冲突文档失败").isEqualTo(1);
            assertThat(task.path("results").toString()).contains("MD5");

            assertThat(docDeleted(docOk1)).isFalse();
            assertThat(docDeleted(docOk2)).isFalse();
            assertThat(docDeleted(docConflict)).as("冲突文档仍在回收站").isTrue();
            assertThat(docB).isPositive();
        } finally {
            purge(kbId);
        }
    }

    // ==================================================================
    // TC-DR3：批量永久物理删除（只删元数据；正常文档删不动）
    // ==================================================================

    @Test
    @DisplayName("TC-DR3：批量永久删除回收站文档，元数据被删除；正常状态文档被拒绝")
    void batchRemoveShouldPurgeMetadataOnly() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, uniqueName("TC-DR3"));
        try {
            long docDeleted = upload(token, kbId, "dr3-del.txt", "TC-DR3 待删");
            long docLive = upload(token, kbId, "dr3-live.txt", "TC-DR3 正常");
            String objectKey = objectKeyOf(docDeleted);
            deleteDocument(token, docDeleted);

            String body = mockMvc.perform(post("/api/doc/recycle/batch/remove")
                            .header("Authorization", "Bearer " + token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"ids\":[" + docDeleted + "," + docLive + "]}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            JsonNode task = waitTask(token, objectMapper.readTree(body).path("data").path("taskId").asText());
            assertThat(task.path("success").asInt()).as("回收站文档删除成功").isEqualTo(1);
            assertThat(task.path("skipped").asInt()).as("正常状态文档被拒绝").isEqualTo(1);
            assertThat(task.path("results").toString())
                    .as("应说明保留文件/向量/chunk").contains("MinIO 文件、Milvus 向量与 chunk 数据保留")
                    .contains("禁止物理删除");

            assertThat(docRowCount(docDeleted)).as("文档元数据已删除").isZero();
            assertThat(docRowCount(docLive)).as("正常文档未被删除").isEqualTo(1);
            assertThat(objectKey).as("对象键仍可从记录中查到（说明删除前确有文件引用）").isNotEmpty();
        } finally {
            purge(kbId);
        }
    }

    // ==================================================================
    // TC-DR4：所属知识库已删除 → 文档禁止恢复
    // ==================================================================

    @Test
    @DisplayName("TC-DR4：所属知识库已被删除时，文档恢复被禁止且数据无变更")
    void restoreShouldBeRejectedWhenKbDeleted() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, uniqueName("TC-DR4"));
        try {
            long docId = upload(token, kbId, "dr4.txt", "TC-DR4 内容");
            // 删除知识库（级联逻辑删除文档）
            mockMvc.perform(delete("/api/knowledge-bases/" + kbId)
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0));
            assertThat(docDeleted(docId)).as("级联删除后文档为逻辑删除状态").isTrue();

            String body = mockMvc.perform(post("/api/doc/recycle/" + docId + "/restore")
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andExpect(jsonPath("$.data.failed").value(1))
                    .andExpect(jsonPath("$.data.success").value(0))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertThat(body).as("应给出禁止恢复的原因").contains("所属知识库已删除");

            assertThat(docDeleted(docId)).as("数据无变更：文档仍为已删除").isTrue();
        } finally {
            purge(kbId);
        }
    }

    // ==================================================================
    // TC-DR5：普通用户访问文档回收站接口 → 20002
    // ==================================================================

    @Test
    @DisplayName("TC-DR5：普通用户访问文档回收站接口返回 20002")
    void plainUserShouldBeRejected() throws Exception {
        String admin = login("admin", "123456");
        String viewer = login("viewer", "123456");
        long kbId = createKnowledgeBase(admin, uniqueName("TC-DR5"));
        try {
            long docId = upload(admin, kbId, "dr5.txt", "TC-DR5 内容");
            deleteDocument(admin, docId);

            assertThat(codeOfGet(viewer, "/api/doc/recycle")).isEqualTo(20002);
            assertThat(codeOfGet(viewer, "/api/doc/recycle/" + docId)).isEqualTo(20002);
            assertThat(codeOfPost(viewer, "/api/doc/recycle/" + docId + "/restore", null)).isEqualTo(20002);
            assertThat(codeOfPost(viewer, "/api/doc/recycle/batch/restore", "{\"ids\":[" + docId + "]}"))
                    .isEqualTo(20002);
            assertThat(codeOfPost(viewer, "/api/doc/recycle/batch/remove", "{\"ids\":[" + docId + "]}"))
                    .isEqualTo(20002);
            assertThat(codeOfGet(viewer, "/api/doc/recycle/batch/status/not-exists")).isEqualTo(20002);
            assertThat(docDeleted(docId)).as("数据未被改动").isTrue();
        } finally {
            purge(kbId);
        }
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    private JsonNode waitTask(String token, String taskId) throws Exception {
        long deadline = System.currentTimeMillis() + 30_000L;
        JsonNode last = null;
        while (System.currentTimeMillis() < deadline) {
            String body = mockMvc.perform(get("/api/doc/recycle/batch/status/" + taskId)
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            last = objectMapper.readTree(body).path("data");
            if ("COMPLETED".equals(last.path("status").asText())) {
                return last;
            }
            Thread.sleep(120L);
        }
        throw new AssertionError("批量任务未在超时时间内完成：" + last);
    }

    private int codeOfGet(String token, String path) throws Exception {
        String body = mockMvc.perform(get(path).header("Authorization", "Bearer " + token))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("code").asInt();
    }

    private int codeOfPost(String token, String path, String json) throws Exception {
        var request = post(path).header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON);
        if (json != null) {
            request = request.content(json);
        }
        String body = mockMvc.perform(request).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("code").asInt();
    }

    private JsonNode listRecycle(String token, long kbId, String fileName) throws Exception {
        String path = "/api/doc/recycle?current=1&size=100&kbId=" + kbId
                + (fileName == null ? "" : "&fileName=" + fileName);
        String body = mockMvc.perform(get(path).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data").path("records");
    }

    private JsonNode findById(JsonNode records, long id) {
        for (JsonNode node : records) {
            if (node.path("id").asLong() == id) {
                return node;
            }
        }
        return null;
    }

    private List<Long> aliveDocIds(String token, long kbId) throws Exception {
        String body = mockMvc.perform(get("/api/documents?kbId=" + kbId + "&current=1&size=100")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        List<Long> ids = new ArrayList<>();
        for (JsonNode node : objectMapper.readTree(body).path("data").path("records")) {
            ids.add(node.path("id").asLong());
        }
        return ids;
    }

    private String uniqueName(String prefix) {
        return prefix + "-" + System.nanoTime();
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

    private long createKnowledgeBase(String token, String name) throws Exception {
        String body = mockMvc.perform(post("/api/knowledge-bases")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\",\"visibility\":0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data").path("id").asLong();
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

    private boolean docDeleted(long docId) {
        Integer value = jdbcTemplate.queryForObject(
                "SELECT deleted FROM kb_document WHERE id = ?", Integer.class, docId);
        return value != null && value == 1;
    }

    private String objectKeyOf(long docId) {
        try {
            return jdbcTemplate.queryForObject(
                    "SELECT object_key FROM kb_document WHERE id = ?", String.class, docId);
        } catch (Exception ex) {
            return null;
        }
    }

    private long aliveDocCount(long kbId) {
        Long value = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM kb_document WHERE kb_id = ? AND deleted = 0", Long.class, kbId);
        return value == null ? 0L : value;
    }

    private int dbDocCount(long kbId) {
        Integer value = jdbcTemplate.queryForObject(
                "SELECT doc_count FROM kb_knowledge_base WHERE id = ?", Integer.class, kbId);
        return value == null ? -1 : value;
    }

    private int docRowCount(long docId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM kb_document WHERE id = ?", Integer.class, docId);
        return count == null ? 0 : count;
    }

    private void purge(long kbId) {
        jdbcTemplate.update("DELETE FROM kb_chunk WHERE doc_id IN (SELECT id FROM kb_document WHERE kb_id = ?)", kbId);
        jdbcTemplate.update("DELETE FROM kb_document WHERE kb_id = ?", kbId);
        jdbcTemplate.update("DELETE FROM kb_member WHERE kb_id = ?", kbId);
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id = ?", kbId);
        docCountRedisStore.overwrite(kbId, 0);
    }
}
