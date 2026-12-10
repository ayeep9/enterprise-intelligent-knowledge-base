package com.enterprise.kb.knowledgebase;

import com.enterprise.kb.knowledgebase.alert.CountInspectAlertPublisher;
import com.enterprise.kb.knowledgebase.service.KbCountInspectService;
import com.enterprise.kb.knowledgebase.store.DocCountRedisStore;
import com.enterprise.kb.knowledgebase.store.KbCountInspectStore;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P2-09】知识库计数巡检验收测试（TC-I1～TC-I4）。
 *
 * <p><b>测试策略</b>：把 {@code kb.count-inspect.batch-size=1}、{@code batch-sleep-ms=120} 调小/调慢，
 * 让巡检既能快跑完又能提供足够长的"运行中"窗口（用于验证互斥与轮询）；
 * 关闭 P2-07 定时同步，避免其把人为制造的偏差提前抹平。</p>
 *
 * <p><b>偏差制造</b>：直接修改数据库 {@code doc_count} 与 Redis 计数（巡检是只读的，
 * 测试结束会恢复/清理），并断言巡检"检出但不修复"。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.count-inspect.batch-size=1",
        "kb.count-inspect.batch-sleep-ms=120",
        "kb.count-inspect.deviation-threshold=0",
        "kb.doc-count.sync-enabled=false"
})
@AutoConfigureMockMvc
@DisplayName("P2-09：知识库计数巡检")
@org.junit.jupiter.api.Tag("integration")
class KbCountInspectTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private KbCountInspectService inspectService;

    @Autowired
    private DocCountRedisStore docCountRedisStore;

    @Autowired
    private KbCountInspectStore inspectStore;

    /** 替换告警发布器：捕获告警调用（同时避免测试环境真的发 webhook） */
    @MockitoBean
    private CountInspectAlertPublisher alertPublisher;

    // ==================================================================
    // TC-I1：制造偏差 → 巡检检出 → 异常记录 + 告警日志
    // ==================================================================

    @Test
    @DisplayName("TC-I1：巡检检出计数偏差，写入异常记录并发出告警（且不修改计数数据）")
    void inspectShouldDetectDeviationAndAlert() throws Exception {
        String token = login();
        long kbId = createKnowledgeBase(token, uniqueName("TC-I1"));
        try {
            upload(token, kbId, "i1.txt", "TC-I1 内容");
            long alive = aliveCount(kbId);
            // 制造偏差：数据库与 Redis 都改错
            jdbcTemplate.update("UPDATE kb_knowledge_base SET doc_count = 42 WHERE id = ?", kbId);
            docCountRedisStore.overwrite(kbId, 77);

            JsonNode status = runAndWait(token, 120_000L);

            assertThat(status.path("anomalies").asLong()).as("应检出至少 1 个异常").isGreaterThanOrEqualTo(1);
            assertThat(status.path("logs").toString()).as("日志应包含偏差明细").contains("偏差 kbId=" + kbId);
            assertThat(status.path("message").asText()).contains("巡检完成");

            // 异常记录已落库
            Map<String, Object> record = jdbcTemplate.queryForMap(
                    "SELECT kb_id, alive_count, db_count, redis_count, max_deviation FROM kb_count_inspect_record "
                            + "WHERE kb_id = ? ORDER BY inspect_time DESC LIMIT 1", kbId);
            assertThat(((Number) record.get("alive_count")).longValue()).isEqualTo(alive);
            assertThat(((Number) record.get("db_count")).longValue()).isEqualTo(42L);
            assertThat(((Number) record.get("redis_count")).longValue()).isEqualTo(77L);
            assertThat(((Number) record.get("max_deviation")).longValue())
                    .as("最大偏差 = max(|alive-db|, |alive-redis|)").isEqualTo(Math.max(Math.abs(alive - 42), Math.abs(alive - 77)));

            // 发出告警
            verify(alertPublisher, atLeastOnce()).publish(anyString(), anyString(), any(Map.class));

            // 只读：巡检不得修改任何计数
            assertThat(dbDocCount(kbId)).as("巡检不修改数据库计数").isEqualTo(42);
            assertThat(redisCount(kbId)).as("巡检不修改 Redis 计数").contains(77L);
        } finally {
            purge(kbId);
        }
    }

    // ==================================================================
    // TC-I2：多库混合（正常 + 异常）→ 只记异常，整体跑完
    // ==================================================================

    @Test
    @DisplayName("TC-I2：多知识库混合场景，只记录异常知识库，巡检完整跑完")
    void inspectShouldOnlyRecordAnomaliesAndComplete() throws Exception {
        String token = login();
        long kbOk = createKnowledgeBase(token, uniqueName("TC-I2-OK"));
        long kbBad = createKnowledgeBase(token, uniqueName("TC-I2-BAD"));
        try {
            upload(token, kbOk, "i2-ok.txt", "TC-I2 OK");
            upload(token, kbBad, "i2-bad.txt", "TC-I2 BAD");
            // OK 库保持一致
            jdbcTemplate.update("UPDATE kb_knowledge_base SET doc_count = 1 WHERE id = ?", kbOk);
            docCountRedisStore.overwrite(kbOk, 1);
            // BAD 库制造偏差
            jdbcTemplate.update("UPDATE kb_knowledge_base SET doc_count = 5 WHERE id = ?", kbBad);
            docCountRedisStore.overwrite(kbBad, 9);

            JsonNode status = runAndWait(token, 120_000L);

            assertThat(status.path("message").asText()).contains("巡检完成");
            assertThat(status.path("failed").asLong()).as("不应有读取失败").isZero();
            assertThat(status.path("processed").asLong())
                    .as("应处理完全部知识库")
                    .isEqualTo(status.path("total").asLong());

            // OK 库没有异常记录
            Integer okRecords = jdbcTemplate.queryForObject(
                    "SELECT COUNT(1) FROM kb_count_inspect_record WHERE kb_id = ?", Integer.class, kbOk);
            assertThat(okRecords).as("一致的知识库不应产生异常记录").isZero();
            // BAD 库有异常记录
            Integer badRecords = jdbcTemplate.queryForObject(
                    "SELECT COUNT(1) FROM kb_count_inspect_record WHERE kb_id = ?", Integer.class, kbBad);
            assertThat(badRecords).as("偏差知识库应产生异常记录").isGreaterThanOrEqualTo(1);
        } finally {
            purge(kbOk);
            purge(kbBad);
        }
    }

    // ==================================================================
    // TC-I3：分布式锁保证同一时间只有一个实例执行巡检
    // ==================================================================

    @Test
    @DisplayName("TC-I3：巡检运行中并发触发被拦截，分布式锁只允许一个任务执行")
    void concurrentRunShouldBeBlockedByDistributedLock() throws Exception {
        String token = login();
        try {
            mockMvc.perform(post("/api/kb/count/inspect/run")
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.running").value(true));

            ExecutorService pool = Executors.newFixedThreadPool(3);
            try {
                List<Future<String>> futures = List.of(
                        pool.submit(() -> postRun(token)),
                        pool.submit(() -> postRun(token)),
                        pool.submit(() -> postRun(token)));
                for (Future<String> future : futures) {
                    JsonNode node = objectMapper.readTree(future.get(30, TimeUnit.SECONDS));
                    assertThat(node.path("code").asInt()).isZero();
                    assertThat(node.path("data").path("message").asText())
                            .as("重复触发应被拦截（未重复触发 / 锁被占用）")
                            .satisfiesAnyOf(
                                    message -> assertThat(message).contains("未重复触发"),
                                    message -> assertThat(message).contains("分布式锁被占用"));
                }
            } finally {
                pool.shutdownNow();
            }

            // 直接验证锁语义：任务运行期间第二个持锁者拿不到锁
            Optional<String> second = inspectStore.tryLock(Duration.ofSeconds(30));
            if (inspectStatus(token).path("running").asBoolean()) {
                assertThat(second).as("巡检运行中不应能重复获得锁").isEmpty();
            } else if (second.isPresent()) {
                inspectStore.releaseLock(second.get());
            }
            waitIdle(token, 120_000L);
        } finally {
            // 兜底：确认锁最终被释放
            Optional<String> token2 = inspectStore.tryLock(Duration.ofSeconds(5));
            token2.ifPresent(inspectStore::releaseLock);
        }
    }

    // ==================================================================
    // TC-I4：手动触发异步执行，可轮询进度与结果
    // ==================================================================

    @Test
    @DisplayName("TC-I4：手动触发巡检接口异步执行，轮询可获得进度与最终结果")
    void manualRunShouldBeAsyncAndPollable() throws Exception {
        String token = login();
        JsonNode started = objectMapper.readTree(postRun(token));
        assertThat(started.path("code").asInt()).isZero();
        assertThat(started.path("data").path("running").asBoolean()).as("应立即返回运行中").isTrue();
        assertThat(started.path("data").path("trigger").asText()).isEqualTo("MANUAL");
        // total 由异步任务启动后统计，创建响应里可能仍为 0；轮询到初始化后再断言（避免时序脆弱）
        JsonNode withTotal = inspectStatus(token);
        long totalDeadline = System.currentTimeMillis() + 10_000L;
        while (withTotal.path("total").asLong() == 0L && System.currentTimeMillis() < totalDeadline) {
            Thread.sleep(100L);
            withTotal = inspectStatus(token);
        }
        assertThat(withTotal.path("total").asLong()).as("总数应已初始化").isGreaterThan(0);

        JsonNode finished = waitIdle(token, 120_000L);
        assertThat(finished.path("running").asBoolean()).isFalse();
        assertThat(finished.path("endTime").isNull()).isFalse();
        assertThat(finished.path("message").asText()).contains("巡检完成");
        assertThat(finished.path("processed").asLong()).isGreaterThan(0);
        assertThat(finished.path("startTime").isNull()).isFalse();

        // 状态接口可重复查询（空闲态返回最近一次结果）
        JsonNode again = inspectStatus(token);
        assertThat(again.path("processed").asLong()).isEqualTo(finished.path("processed").asLong());
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    private String postRun(String token) throws Exception {
        return mockMvc.perform(post("/api/kb/count/inspect/run")
                        .header("Authorization", "Bearer " + token))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private JsonNode inspectStatus(String token) throws Exception {
        String body = mockMvc.perform(get("/api/kb/count/inspect/status")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data");
    }

    /** 手动触发巡检并轮询至结束 */
    private JsonNode runAndWait(String token, long timeoutMs) throws Exception {
        mockMvc.perform(post("/api/kb/count/inspect/run")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
        return waitIdle(token, timeoutMs);
    }

    private JsonNode waitIdle(String token, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        JsonNode last = inspectStatus(token);
        while (last.path("running").asBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(200L);
            last = inspectStatus(token);
        }
        return last;
    }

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

    private void upload(String token, long kbId, String fileName, String content) throws Exception {
        mockMvc.perform(multipart("/api/documents/upload/simple")
                        .file(new MockMultipartFile("file", fileName, "text/plain",
                                content.getBytes(StandardCharsets.UTF_8)))
                        .param("kbId", String.valueOf(kbId))
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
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

    /** 清理：异常记录、文档、切片、知识库、Redis 计数键 */
    private void purge(long kbId) {
        jdbcTemplate.update("DELETE FROM kb_count_inspect_record WHERE kb_id = ?", kbId);
        jdbcTemplate.update("DELETE FROM kb_chunk WHERE doc_id IN (SELECT id FROM kb_document WHERE kb_id = ?)", kbId);
        jdbcTemplate.update("DELETE FROM kb_document WHERE kb_id = ?", kbId);
        jdbcTemplate.update("DELETE FROM kb_member WHERE kb_id = ?", kbId);
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id = ?", kbId);
        docCountRedisStore.overwrite(kbId, 0);
    }

    /** 供断言的辅助（避免未使用告警） */
    @SuppressWarnings("unused")
    private final AtomicInteger unused = new AtomicInteger();
}
