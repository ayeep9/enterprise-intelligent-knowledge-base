package com.enterprise.kb.knowledgebase;

import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.knowledgebase.service.KbCountRecalcService;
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
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P2-08】知识库计数全量/单库重算修复验收测试（TC-R1～TC-R4）。
 *
 * <p><b>测试策略</b>：把 {@code kb.count.recalc.batch-size=1}、{@code batch-sleep-ms=150}
 * 调小/调慢，使"全量重算"在测试中既快又能提供足够长的运行窗口（用于验证互斥锁）；
 * 关闭 P2-07 的定时计数同步，避免其掩盖重算结果。</p>
 *
 * <p><b>脏数据制造</b>：直接改数据库 {@code doc_count} 与 Redis 计数，并（TC-R1）用裸 SQL 物理删除文档行，
 * 精确复现"裸 SQL 删除绕过计数递减"的真实故障场景。</p>
 *
 * <p>并发与异步用例需要真实提交，因此本类不使用测试事务，结束时清理知识库、文档与 Redis 键。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.count.recalc.batch-size=1",
        "kb.count.recalc.batch-sleep-ms=150",
        "kb.doc-count.sync-enabled=false"
})
@AutoConfigureMockMvc
@DisplayName("P2-08：知识库计数重算修复")
@org.junit.jupiter.api.Tag("integration")
class KbCountRecalcTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private KbCountRecalcService recalcService;

    @Autowired
    private DocCountRedisStore docCountRedisStore;

    /** 用于 TC-R2 模拟"单个知识库重算失败" */
    @MockitoSpyBean
    private KbDocumentMapper kbDocumentMapper;

    // ==================================================================
    // TC-R1：单知识库重算修复脏数据，三方（Redis / DB / 真实行数）对齐
    // ==================================================================

    @Test
    @DisplayName("TC-R1：单库重算后 Redis、数据库 doc_count 与真实存活行数三者对齐")
    void singleKbRecalcShouldFixDirtyCount() throws Exception {
        String token = login();
        long kbId = createKnowledgeBase(token, uniqueName("TC-R1"));
        try {
            upload(token, kbId, "r1-a.txt", "TC-R1 内容 A");
            upload(token, kbId, "r1-b.txt", "TC-R1 内容 B");
            long third = upload(token, kbId, "r1-c.txt", "TC-R1 内容 C");
            assertThat(aliveCount(kbId)).isEqualTo(3);

            // 制造脏数据：裸 SQL 物理删除一行文档（绕过计数递减），并把两处计数改错
            jdbcTemplate.update("DELETE FROM kb_chunk WHERE doc_id = ?", third);
            jdbcTemplate.update("DELETE FROM kb_document WHERE id = ?", third);
            jdbcTemplate.update("UPDATE kb_knowledge_base SET doc_count = 99 WHERE id = ?", kbId);
            docCountRedisStore.overwrite(kbId, 88);

            assertThat(aliveCount(kbId)).as("真实存活行数").isEqualTo(2);
            assertThat(dbDocCount(kbId)).as("数据库脏数据").isEqualTo(99);
            assertThat(redisCount(kbId)).as("Redis 脏数据").contains(88L);

            String body = mockMvc.perform(post("/api/kb/count/recalc/" + kbId)
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andExpect(jsonPath("$.data.running").value(false))
                    .andExpect(jsonPath("$.data.processed").value(1))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertThat(body).as("结果应说明已修正").contains("真实存活行数");

            assertThat(dbDocCount(kbId)).as("数据库应对齐真实行数").isEqualTo(2);
            assertThat(redisCount(kbId)).as("Redis 应对齐真实行数").contains(2L);
            assertThat(aliveCount(kbId)).isEqualTo(2);
        } finally {
            purge(kbId);
        }
    }

    // ==================================================================
    // TC-R2：全量重算，多库脏数据全部修复；单库异常不中断整体任务
    // ==================================================================

    @Test
    @DisplayName("TC-R2：全量重算修复多库脏数据，单个知识库异常不阻断整体任务")
    void fullRecalcShouldFixAllAndTolerateSingleFailure() throws Exception {
        String token = login();
        long kbA = createKnowledgeBase(token, uniqueName("TC-R2-A"));
        long kbB = createKnowledgeBase(token, uniqueName("TC-R2-B"));
        long kbBad = createKnowledgeBase(token, uniqueName("TC-R2-BAD"));
        try {
            upload(token, kbA, "r2-a.txt", "TC-R2 A");
            upload(token, kbB, "r2-b1.txt", "TC-R2 B1");
            upload(token, kbB, "r2-b2.txt", "TC-R2 B2");
            upload(token, kbBad, "r2-bad.txt", "TC-R2 BAD");

            // 三个库都制造脏数据
            jdbcTemplate.update("UPDATE kb_knowledge_base SET doc_count = 77 WHERE id IN (?, ?, ?)", kbA, kbB, kbBad);
            for (long id : List.of(kbA, kbB, kbBad)) {
                docCountRedisStore.overwrite(id, 66);
            }
            // 让 BAD 库在统计存活行数时抛异常
            doThrow(new RuntimeException("模拟单库重算失败")).when(kbDocumentMapper).countAliveByKbId(kbBad);
            try {
                mockMvc.perform(post("/api/kb/count/recalc/all")
                                .header("Authorization", "Bearer " + token))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.code").value(0))
                        .andExpect(jsonPath("$.data.running").value(true));

                JsonNode finalStatus = waitIdle(token, 120_000L);

                assertThat(finalStatus.path("running").asBoolean()).isFalse();
                assertThat(finalStatus.path("message").asText())
                        .as("整体任务应正常结束，而不是因单库异常中断")
                        .contains("全量重算完成");
                assertThat(finalStatus.path("failed").asLong())
                        .as("应有 1 个知识库失败并记录").isGreaterThanOrEqualTo(1);
                assertThat(finalStatus.path("logs").toString())
                        .as("失败原因应写入日志").contains("模拟单库重算失败");

                // 两个正常库应被修复
                assertThat(dbDocCount(kbA)).as("A 库数据库已对齐").isEqualTo(1);
                assertThat(redisCount(kbA)).contains(1L);
                assertThat(dbDocCount(kbB)).as("B 库数据库已对齐").isEqualTo(2);
                assertThat(redisCount(kbB)).contains(2L);
                // 异常库保持原值（不误改）
                assertThat(dbDocCount(kbBad)).as("失败库不应被改动").isEqualTo(77);
            } finally {
                doAnswer(invocation -> invocation.callRealMethod())
                        .when(kbDocumentMapper).countAliveByKbId(anyLong());
            }
        } finally {
            purge(kbA);
            purge(kbB);
            purge(kbBad);
        }
    }

    // ==================================================================
    // TC-R3：并发提交被分布式锁拦截，只允许一个任务执行
    // ==================================================================

    @Test
    @DisplayName("TC-R3：任务运行中并发提交被拦截，不重复触发重算")
    void concurrentSubmitShouldBeRejectedByLock() throws Exception {
        String token = login();
        long kbId = createKnowledgeBase(token, uniqueName("TC-R3"));
        try {
            upload(token, kbId, "r3.txt", "TC-R3");
            mockMvc.perform(post("/api/kb/count/recalc/all")
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.running").value(true));

            // 并发提交：1 个单库 + 1 个全量，都应被拦截并返回当前任务状态
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<String> single = pool.submit(() -> mockMvc.perform(
                                post("/api/kb/count/recalc/" + kbId)
                                        .header("Authorization", "Bearer " + token))
                        .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
                Future<String> all = pool.submit(() -> mockMvc.perform(
                                post("/api/kb/count/recalc/all")
                                        .header("Authorization", "Bearer " + token))
                        .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));

                for (Future<String> future : List.of(single, all)) {
                    JsonNode node = objectMapper.readTree(future.get(30, TimeUnit.SECONDS));
                    assertThat(node.path("code").asInt()).isZero();
                    assertThat(node.path("data").path("message").asText())
                            .as("应提示未重复触发或锁被占用")
                            .satisfiesAnyOf(
                                    message -> assertThat(message).contains("未重复触发"),
                                    message -> assertThat(message).contains("分布式锁被占用"));
                    assertThat(node.path("data").path("mode").asText())
                            .as("仍在运行的是最初启动的全量任务")
                            .isEqualTo("ALL");
                }
            } finally {
                pool.shutdownNow();
            }
            waitIdle(token, 120_000L);
        } finally {
            purge(kbId);
        }
    }

    // ==================================================================
    // TC-R4：运行中重启 → 任务终止、状态复位、可重新发起
    // ==================================================================

    @Test
    @DisplayName("TC-R4：重算进行中应用重启，任务终止且状态复位，可重新发起")
    void restartDuringRecalcShouldResetStateAndAllowNewTask() throws Exception {
        String token = login();
        long kbId = createKnowledgeBase(token, uniqueName("TC-R4"));
        try {
            upload(token, kbId, "r4.txt", "TC-R4");
            // 让脏值等于真值，避免旧任务线程收尾时干扰断言
            long truth = aliveCount(kbId);
            jdbcTemplate.update("UPDATE kb_knowledge_base SET doc_count = ? WHERE id = ?", truth, kbId);
            docCountRedisStore.overwrite(kbId, truth);

            mockMvc.perform(post("/api/kb/count/recalc/all")
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.running").value(true));
            assertThat(statusOf(token).path("running").asBoolean())
                    .as("重启前任务处于运行中").isTrue();

            // 模拟应用重启：重新执行启动钩子（状态复位 + 清理遗留锁）
            recalcService.init();

            JsonNode afterRestart = statusOf(token);
            assertThat(afterRestart.path("running").asBoolean())
                    .as("重启后运行状态应复位").isFalse();
            assertThat(afterRestart.path("message").asText())
                    .as("重启后应回到空闲状态").contains("无重算任务");

            // 重启后可以重新发起（遗留锁已被清理）
            mockMvc.perform(post("/api/kb/count/recalc/" + kbId)
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andExpect(jsonPath("$.data.processed").value(1))
                    .andExpect(jsonPath("$.data.running").value(false));

            assertThat(dbDocCount(kbId)).isEqualTo(truth);
            assertThat(redisCount(kbId)).contains(truth);
        } finally {
            purge(kbId);
        }
    }

    // ==================================================================
    // 测试辅助
    // ==================================================================

    private String uniqueName(String prefix) {
        return prefix + "-" + System.nanoTime();
    }

    private String login() throws Exception {
        String body = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"123456\"}"))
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

    private JsonNode statusOf(String token) throws Exception {
        String body = mockMvc.perform(get("/api/kb/count/recalc/status")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data");
    }

    /** 轮询直到任务结束 */
    private JsonNode waitIdle(String token, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        JsonNode last = statusOf(token);
        while (last.path("running").asBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(300L);
            last = statusOf(token);
        }
        return last;
    }

    private long aliveCount(long kbId) {
        Long value = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM kb_document WHERE kb_id = ? AND deleted = 0", Long.class, kbId);
        return value == null ? 0L : value;
    }

    private int dbDocCount(long kbId) {
        Integer value = jdbcTemplate.queryForObject(
                "SELECT doc_count FROM kb_knowledge_base WHERE id = ?", Integer.class, kbId);
        return value == null ? -1 : value;
    }

    private Optional<Long> redisCount(long kbId) {
        return docCountRedisStore.current(kbId);
    }

    /** 清理：物理删除文档/切片/知识库行 + Redis 计数键 */
    private void purge(long kbId) {
        jdbcTemplate.update("DELETE FROM kb_chunk WHERE doc_id IN (SELECT id FROM kb_document WHERE kb_id = ?)", kbId);
        jdbcTemplate.update("DELETE FROM kb_document WHERE kb_id = ?", kbId);
        jdbcTemplate.update("DELETE FROM kb_member WHERE kb_id = ?", kbId);
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id = ?", kbId);
        docCountRedisStore.overwrite(kbId, 0);
    }

    /** 便于断言日志顺序的小工具（保持列表非空语义） */
    @SuppressWarnings("unused")
    private List<String> emptyLogs() {
        return new ArrayList<>();
    }
}
