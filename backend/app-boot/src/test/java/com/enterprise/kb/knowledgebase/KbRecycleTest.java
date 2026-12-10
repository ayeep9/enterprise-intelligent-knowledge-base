package com.enterprise.kb.knowledgebase;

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
 * 【P2-12】知识库回收站验收测试（TC-RC1～TC-RC5；TC-RC6 回归由 P2-07/08/09 用例覆盖）。
 *
 * <p><b>测试策略</b>：通过真实接口"建库 → 上传 → 删库"，再用 SQL 微调文档存活状态，
 * 验证恢复后的三方计数对齐；永久删除验证"只删元数据、正常库删不动"。</p>
 *
 * <p>关闭 P2-07 定时同步与 P2-01 自动补偿，避免后台任务干扰计数断言。</p>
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
@DisplayName("P2-12：知识库回收站")
@org.junit.jupiter.api.Tag("integration")
class KbRecycleTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DocCountRedisStore docCountRedisStore;

    // ==================================================================
    // TC-RC1：删除 → 回收站可见 → 恢复 → 计数三方对齐
    // ==================================================================

    @Test
    @DisplayName("TC-RC1：删除的知识库进入回收站，恢复后回到正常列表且计数三方对齐")
    void restoreShouldBringBackAndAlignCount() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, uniqueName("TC-RC1"));
        try {
            long docId = upload(token, kbId, "rc1.txt", "TC-RC1 内容");
            deleteKnowledgeBase(token, kbId);

            // 回收站可见 + 基本字段
            JsonNode page = listRecycle(token, null);
            JsonNode item = findById(page, kbId);
            assertThat(item).as("删除后应出现在回收站").isNotNull();
            assertThat(item.path("deleteTime").isNull()).as("应记录删除时间").isFalse();
            assertThat(item.path("name").asText()).contains("TC-RC1");

            // 制造"文档仍存活"的场景并弄脏计数：删库已级联逻辑删除文档，这里把它改回存活
            jdbcTemplate.update("UPDATE kb_document SET deleted = 0 WHERE id = ?", docId);
            jdbcTemplate.update("UPDATE kb_knowledge_base SET doc_count = 999 WHERE id = ?", kbId);
            docCountRedisStore.overwrite(kbId, 888);

            // 恢复
            String body = mockMvc.perform(post("/api/kb/recycle/" + kbId + "/restore")
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andExpect(jsonPath("$.data.success").value(1))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertThat(body).as("结果应说明已恢复并校正计数").contains("已恢复");

            // 回到正常列表
            assertThat(aliveKbIds(token)).as("恢复后应回到正常知识库列表").contains(kbId);
            assertThat(findById(listRecycle(token, null), kbId)).as("回收站中不再出现").isNull();

            // 三方对齐：数据库 / Redis / 真实存活行数
            long alive = aliveDocCount(kbId);
            assertThat(alive).isEqualTo(1);
            assertThat(dbDocCount(kbId)).as("数据库计数被重算校正").isEqualTo(1);
            assertThat(docCountRedisStore.current(kbId)).as("Redis 计数被校正").contains(1L);
        } finally {
            purge(kbId);
        }
    }

    // ==================================================================
    // TC-RC2：批量恢复，部分失败（同名冲突）不影响其余
    // ==================================================================

    @Test
    @DisplayName("TC-RC2：批量恢复部分成功部分失败，失败不影响其余知识库")
    void batchRestoreShouldTolerateFailure() throws Exception {
        String token = login("admin", "123456");
        String conflictName = uniqueName("TC-RC2-CONFLICT");
        long kbOk1 = createKnowledgeBase(token, uniqueName("TC-RC2-A"));
        long kbOk2 = createKnowledgeBase(token, uniqueName("TC-RC2-B"));
        long kbConflict = createKnowledgeBase(token, conflictName);
        Long liveKb = null;
        try {
            deleteKnowledgeBase(token, kbOk1);
            deleteKnowledgeBase(token, kbOk2);
            deleteKnowledgeBase(token, kbConflict);
            // 用一个存活同名知识库制造恢复冲突（alive_name 唯一索引）
            liveKb = createKnowledgeBase(token, conflictName);

            String ids = List.of(kbOk1, kbOk2, kbConflict).stream()
                    .map(String::valueOf).collect(Collectors.joining(","));
            String body = mockMvc.perform(post("/api/kb/recycle/batch/restore")
                            .header("Authorization", "Bearer " + token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"ids\":[" + ids + "]}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            JsonNode created = objectMapper.readTree(body).path("data");
            JsonNode task = waitTask(token, created.path("taskId").asText());
            assertThat(task.path("success").asInt()).as("两个正常库恢复成功").isEqualTo(2);
            assertThat(task.path("failed").asInt()).as("同名冲突库失败").isEqualTo(1);
            assertThat(task.path("results").toString()).contains("同名");

            assertThat(aliveKbIds(token)).contains(kbOk1, kbOk2);
            assertThat(findById(listRecycle(token, null), kbConflict)).as("失败库仍在回收站").isNotNull();
        } finally {
            purge(kbOk1);
            purge(kbOk2);
            purge(kbConflict);
            if (liveKb != null) {
                purge(liveKb);
            }
        }
    }

    // ==================================================================
    // TC-RC3：批量永久物理删除（只删元数据；正常库删不动）
    // ==================================================================

    @Test
    @DisplayName("TC-RC3：批量永久删除回收站知识库，元数据被删除；正常状态知识库被拒绝")
    void batchRemoveShouldPurgeMetadataOnly() throws Exception {
        String token = login("admin", "123456");
        long kbDeleted = createKnowledgeBase(token, uniqueName("TC-RC3-DEL"));
        long kbLive = createKnowledgeBase(token, uniqueName("TC-RC3-LIVE"));
        try {
            long docId = upload(token, kbDeleted, "rc3.txt", "TC-RC3 内容");
            deleteKnowledgeBase(token, kbDeleted);

            String body = mockMvc.perform(post("/api/kb/recycle/batch/remove")
                            .header("Authorization", "Bearer " + token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"ids\":[" + kbDeleted + "," + kbLive + "]}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            JsonNode created = objectMapper.readTree(body).path("data");
            JsonNode task = waitTask(token, created.path("taskId").asText());
            assertThat(task.path("success").asInt()).as("回收站记录删除成功").isEqualTo(1);
            assertThat(task.path("skipped").asInt()).as("正常状态知识库被拒绝").isEqualTo(1);
            assertThat(task.path("results").toString())
                    .as("应说明只删元数据").contains("MinIO 文件与 Milvus 向量保留")
                    .contains("禁止物理删除");

            assertThat(kbRowCount(kbDeleted)).as("知识库元数据已删除").isZero();
            assertThat(docRowCount(kbDeleted)).as("文档元数据已删除（含已逻辑删除的行）").isZero();
            assertThat(docRowCountById(docId)).isZero();
            assertThat(kbRowCount(kbLive)).as("正常状态知识库未被删除").isEqualTo(1);
        } finally {
            purge(kbDeleted);
            purge(kbLive);
        }
    }

    // ==================================================================
    // TC-RC4：恢复未删除的知识库 → 跳过且无数据变更
    // ==================================================================

    @Test
    @DisplayName("TC-RC4：尝试恢复未删除知识库，接口返回跳过且无数据变更")
    void restoreUndeletedShouldBeSkipped() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, uniqueName("TC-RC4"));
        try {
            long before = dbDocCount(kbId);
            String body = mockMvc.perform(post("/api/kb/recycle/" + kbId + "/restore")
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andExpect(jsonPath("$.data.skipped").value(1))
                    .andExpect(jsonPath("$.data.success").value(0))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertThat(body).contains("无需恢复");

            assertThat(kbRowCount(kbId)).as("未删除知识库仍在").isEqualTo(1);
            assertThat(dbDocCount(kbId)).as("计数未被改动").isEqualTo((int) before);
            assertThat(aliveKbIds(token)).contains(kbId);
        } finally {
            purge(kbId);
        }
    }

    // ==================================================================
    // TC-RC5：普通用户访问回收站接口 → 20002
    // ==================================================================

    @Test
    @DisplayName("TC-RC5：普通用户访问回收站接口返回 20002")
    void plainUserShouldBeRejected() throws Exception {
        String viewer = login("viewer", "123456");
        long kbId = createKnowledgeBase(login("admin", "123456"), uniqueName("TC-RC5"));
        try {
            deleteKnowledgeBase(login("admin", "123456"), kbId);
            // 列表 / 详情 / 恢复 / 批量恢复 / 批量删除 / 任务进度 全部应拒绝
            assertThat(codeOfGet(viewer, "/api/kb/recycle")).isEqualTo(20002);
            assertThat(codeOfGet(viewer, "/api/kb/recycle/" + kbId)).isEqualTo(20002);
            assertThat(codeOfPost(viewer, "/api/kb/recycle/" + kbId + "/restore", null)).isEqualTo(20002);
            assertThat(codeOfPost(viewer, "/api/kb/recycle/batch/restore", "{\"ids\":[" + kbId + "]}"))
                    .isEqualTo(20002);
            assertThat(codeOfPost(viewer, "/api/kb/recycle/batch/remove", "{\"ids\":[" + kbId + "]}"))
                    .isEqualTo(20002);
            assertThat(codeOfGet(viewer, "/api/kb/recycle/batch/status/not-exists")).isEqualTo(20002);
            assertThat(kbRowCount(kbId)).as("数据未被改动").isEqualTo(1);
        } finally {
            purge(kbId);
        }
    }

    // ==================================================================
    // 辅助
    // ==================================================================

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

    /** 轮询批量任务直到完成并返回最终快照（批量接口是异步的，创建时返回的 success/failed 均为 0） */
    private JsonNode waitTask(String token, String taskId) throws Exception {
        long deadline = System.currentTimeMillis() + 30_000L;
        JsonNode last = null;
        while (System.currentTimeMillis() < deadline) {
            String body = mockMvc.perform(get("/api/kb/recycle/batch/status/" + taskId)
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

    private JsonNode listRecycle(String token, String name) throws Exception {
        String path = "/api/kb/recycle?current=1&size=100" + (name == null ? "" : "&name=" + name);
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

    private List<Long> aliveKbIds(String token) throws Exception {
        String body = mockMvc.perform(get("/api/knowledge-bases")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        List<Long> ids = new ArrayList<>();
        for (JsonNode node : objectMapper.readTree(body).path("data")) {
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

    private void deleteKnowledgeBase(String token, long kbId) throws Exception {
        mockMvc.perform(delete("/api/knowledge-bases/" + kbId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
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

    private int kbRowCount(long kbId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM kb_knowledge_base WHERE id = ?", Integer.class, kbId);
        return count == null ? 0 : count;
    }

    private int docRowCount(long kbId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM kb_document WHERE kb_id = ?", Integer.class, kbId);
        return count == null ? 0 : count;
    }

    private int docRowCountById(long docId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM kb_document WHERE id = ?", Integer.class, docId);
        return count == null ? 0 : count;
    }

    /** 物理清理测试数据（知识库、文档、成员、Redis 计数键） */
    private void purge(long kbId) {
        jdbcTemplate.update("DELETE FROM kb_chunk WHERE doc_id IN (SELECT id FROM kb_document WHERE kb_id = ?)", kbId);
        jdbcTemplate.update("DELETE FROM kb_document WHERE kb_id = ?", kbId);
        jdbcTemplate.update("DELETE FROM kb_member WHERE kb_id = ?", kbId);
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id = ?", kbId);
        docCountRedisStore.overwrite(kbId, 0);
    }
}
