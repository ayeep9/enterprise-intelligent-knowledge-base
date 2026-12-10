package com.enterprise.kb.vector;

import com.enterprise.kb.vector.store.VectorDeadLetterCleanStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P2-11】死信自动/手动清理验收测试（TC-C1～TC-C5；TC-C6 回归由 P2-03/P2-10 用例覆盖）。
 *
 * <p><b>测试策略</b>：把保留窗口调到最小（成功/归档均保留 1 天），并把
 * {@code failed-keep-count} 设为 1~2、单次上限设为 3，用显式 {@code create_time} 构造"到期/未到期"数据；
 * 关闭 P2-01 的自动补偿重试（否则 status=0 的行会被自动改成成功，干扰断言）。</p>
 *
 * <p>测试数据统一使用 doc_id 段 994000~995000，结束按该段清理。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.vector.gc.enabled=false",
        "kb.vector.dl.clean.success-retain-days=1",
        "kb.vector.dl.clean.archived-retain-days=1",
        "kb.vector.dl.clean.failed-keep-count=2",
        "kb.vector.dl.clean.max-rows-per-run=3",
        "kb.vector.dl.clean.batch-size=2",
        "kb.vector.dl.clean.batch-sleep-ms=5"
})
@AutoConfigureMockMvc
@DisplayName("P2-11：死信自动清理")
@org.junit.jupiter.api.Tag("integration")
class VectorDeadLetterCleanTest {

    private static final long ID_BASE = 994_000L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private VectorDeadLetterCleanStore cleanStore;

    // ==================================================================
    // TC-C1：成功死信到期被物理删除，未到期保留
    // ==================================================================

    @Test
    @DisplayName("TC-C1：超过保留天数的成功死信被物理删除，未到期的保留")
    void expiredSuccessShouldBeDeleted() throws Exception {
        String token = loginAdmin();
        List<Long> ids = new ArrayList<>();
        try {
            ids.add(insert(994_001L, 1, daysAgo(3)));   // 到期 → 删
            ids.add(insert(994_002L, 1, daysAgo(2)));   // 到期 → 删
            ids.add(insert(994_003L, 1, LocalDateTime.now())); // 未到期 → 留

            runSync(token);

            assertThat(exists(994_001L)).isFalse();
            assertThat(exists(994_002L)).isFalse();
            assertThat(exists(994_003L)).as("未到期的成功记录必须保留").isTrue();

            JsonNode log = latestLog(token);
            assertThat(log.path("deletedSuccess").asInt())
                    .as("至少清理掉本用例构造的 2 条到期成功记录（共享开发库中可能还有其它到期记录）")
                    .isGreaterThanOrEqualTo(2);
            assertThat(log.path("triggerType").asText()).isEqualTo("MANUAL");
            assertThat(log.path("status").asText()).isEqualTo("COMPLETED");
            assertThat(log.path("deletedArchived").asInt()).isZero();
        } finally {
            purge(ids);
        }
    }

    // ==================================================================
    // TC-C2：归档到期被清理；待重试(status=0)不被清理
    // ==================================================================

    @Test
    @DisplayName("TC-C2：到期归档死信被清理，待重试(status=0)死信不被清理")
    void expiredArchivedShouldBeDeletedButPendingKept() throws Exception {
        String token = loginAdmin();
        List<Long> ids = new ArrayList<>();
        try {
            // 归档：1 条到期 + 1 条未到期（failed-keep-count=2 → 只有 2 条，保留规则会保护全部）
            ids.add(insert(994_101L, 2, daysAgo(5)));
            ids.add(insert(994_102L, 2, LocalDateTime.now()));
            // 待重试：即使很旧也不能被清理
            ids.add(insert(994_103L, 0, daysAgo(30)));

            runSync(token);

            assertThat(exists(994_101L)).as("归档记录总数(2)未超过保留条数(2)，受保留规则保护").isTrue();
            assertThat(exists(994_102L)).isTrue();
            assertThat(exists(994_103L)).as("status=0 永远不自动清理").isTrue();

            JsonNode log = latestLog(token);
            assertThat(log.path("keptFailed").asInt()).as("保留的归档条数").isEqualTo(2);
            assertThat(log.path("deletedArchived").asInt()).isZero();
        } finally {
            purge(ids);
        }
    }

    // ==================================================================
    // TC-C3：失败(归档)记录超出保留条数，旧的被清理，保留最新 N 条
    // ==================================================================

    @Test
    @DisplayName("TC-C3：归档记录超过保留条数时，旧的到期记录被清理，保留最新 N 条")
    void archivedBeyondKeepCountShouldBeCleanedOldestFirst() throws Exception {
        String token = loginAdmin();
        List<Long> ids = new ArrayList<>();
        try {
            // 4 条归档，全部"到期"（3 天前）；failed-keep-count=2 → 必须保留最新 2 条
            List<Long> archivedIds = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                long docId = 994_200L + i;
                long id = insert(docId, 2, daysAgo(3));
                ids.add(id);
                archivedIds.add(id);
            }

            runSync(token);

            // 雪花ID 递增：largest 2 为新，其余应被删除
            List<Long> sorted = archivedIds.stream().sorted().toList();
            assertThat(existsById(sorted.get(0))).as("最旧的归档记录应被清理").isFalse();
            assertThat(existsById(sorted.get(1))).as("第二旧的归档记录应被清理").isFalse();
            assertThat(existsById(sorted.get(2))).as("保留最新 N 条（第 3 新）").isTrue();
            assertThat(existsById(sorted.get(3))).as("保留最新 N 条（最新）").isTrue();

            JsonNode log = latestLog(token);
            assertThat(log.path("deletedArchived").asInt()).isEqualTo(2);
            assertThat(log.path("keptFailed").asInt()).isEqualTo(2);
        } finally {
            purge(ids);
        }
    }

    // ==================================================================
    // TC-C4：手动触发清理（异步）+ 日志正确记录
    // ==================================================================

    @Test
    @DisplayName("TC-C4：手动触发清理接口异步执行，完成后日志正确记录清理条数")
    void manualRunShouldBeAsyncAndLogResult() throws Exception {
        String token = loginAdmin();
        List<Long> ids = new ArrayList<>();
        try {
            ids.add(insert(994_301L, 1, daysAgo(4)));
            ids.add(insert(994_302L, 1, daysAgo(4)));
            ids.add(insert(994_303L, 1, daysAgo(4)));

            // 触发：立即返回 running=true（异步）
            String runBody = mockMvc.perform(post("/api/vector/dead-letters/clean/run")
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andExpect(jsonPath("$.data.running").value(true))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertThat(runBody).contains("清理任务已启动");

            // 轮询配置接口直到不再运行
            waitIdle(token, 30_000L);

            assertThat(exists(994_301L)).isFalse();
            assertThat(exists(994_302L)).isFalse();
            assertThat(exists(994_303L)).isFalse();
            JsonNode log = latestLog(token);
            assertThat(log.path("deletedSuccess").asInt()).isEqualTo(3);
            assertThat(log.path("finishedAt").isNull()).isFalse();
            assertThat(log.path("durationMs").asLong()).isGreaterThanOrEqualTo(0L);
        } finally {
            purge(ids);
        }
    }

    // ==================================================================
    // TC-C5：并发触发被分布式锁拦截
    // ==================================================================

    @Test
    @DisplayName("TC-C5：并发触发手动清理，分布式锁保证同一时间只运行一个任务")
    void concurrentRunShouldBeBlockedByLock() throws Exception {
        String token = loginAdmin();
        List<Long> ids = new ArrayList<>();
        try {
            // 造足够多的到期数据，让首个任务有执行窗口
            for (int i = 0; i < 6; i++) {
                ids.add(insert(994_400L + i, 1, daysAgo(5)));
            }
            mockMvc.perform(post("/api/vector/dead-letters/clean/run")
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.running").value(true));

            ExecutorService pool = Executors.newFixedThreadPool(3);
            try {
                List<Future<String>> futures = List.of(
                        pool.submit(() -> runRaw(token)),
                        pool.submit(() -> runRaw(token)),
                        pool.submit(() -> runRaw(token)));
                int rejected = 0;
                for (Future<String> future : futures) {
                    JsonNode node = objectMapper.readTree(future.get(30, TimeUnit.SECONDS));
                    String message = node.path("data").path("lastMessage").asText();
                    if (message.contains("未重复触发") || message.contains("分布式锁被占用")) {
                        rejected++;
                    }
                }
                assertThat(rejected).as("并发触发应全部被拦截").isEqualTo(3);
            } finally {
                pool.shutdownNow();
            }

            // 直接验证锁语义：清理运行期间第二个持锁者拿不到锁
            Optional<String> second = cleanStore.tryLock(Duration.ofSeconds(10));
            JsonNode config = objectMapper.readTree(// 运行中则拿不到锁
                    mockMvc.perform(get("/api/vector/dead-letters/clean/config")
                                    .header("Authorization", "Bearer " + token))
                            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
            if (config.path("running").asBoolean()) {
                assertThat(second).as("运行中不应能重复获得锁").isEmpty();
            } else {
                second.ifPresent(cleanStore::releaseLock);
            }
            waitIdle(token, 30_000L);
        } finally {
            purge(ids);
        }
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    private String runRaw(String token) throws Exception {
        return mockMvc.perform(post("/api/vector/dead-letters/clean/run")
                        .header("Authorization", "Bearer " + token))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    /** 触发一次清理并等待结束 */
    private void runSync(String token) throws Exception {
        mockMvc.perform(post("/api/vector/dead-letters/clean/run")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
        waitIdle(token, 30_000L);
    }

    private void waitIdle(String token, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            String body = mockMvc.perform(get("/api/vector/dead-letters/clean/config")
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            if (!objectMapper.readTree(body).path("data").path("running").asBoolean()) {
                return;
            }
            Thread.sleep(120L);
        }
        throw new AssertionError("清理任务未在超时时间内结束");
    }

    private JsonNode latestLog(String token) throws Exception {
        String body = mockMvc.perform(get("/api/vector/dead-letters/clean/log?current=1&size=1")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode records = objectMapper.readTree(body).path("data").path("records");
        assertThat(records.isArray() && records.size() > 0).as("应存在清理日志").isTrue();
        return records.get(0);
    }

    private String loginAdmin() throws Exception {
        String body = mockMvc.perform(post("/api/auth/login")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"123456\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data").path("token").asText();
    }

    private LocalDateTime daysAgo(int days) {
        return LocalDateTime.now().minusDays(days);
    }

    /** 插入一条死信（指定创建时间），返回ID */
    private long insert(long docId, int status, LocalDateTime createTime) {
        long id = ID_BASE + (docId % 1000);
        jdbcTemplate.update("DELETE FROM kb_vector_delete_dl WHERE id = ?", id);
        jdbcTemplate.update("INSERT INTO kb_vector_delete_dl "
                        + "(id, doc_id, kb_id, chunk_ids, retry_count, max_retry, status, error_msg, "
                        + " next_retry_time, create_time) VALUES (?, ?, 1, ?, 0, 5, ?, ?, NOW(), ?)",
                id, docId, "chunk-" + docId, status, "原始失败原因", createTime);
        return id;
    }

    private boolean exists(long docId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM kb_vector_delete_dl WHERE doc_id = ?", Integer.class, docId);
        return count != null && count > 0;
    }

    private boolean existsById(long id) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM kb_vector_delete_dl WHERE id = ?", Integer.class, id);
        return count != null && count > 0;
    }

    private void purge(List<Long> ids) {
        for (Long id : ids) {
            jdbcTemplate.update("DELETE FROM kb_vector_delete_dl WHERE id = ?", id);
        }
        jdbcTemplate.update("DELETE FROM kb_vector_delete_dl WHERE doc_id BETWEEN 994000 AND 995000");
    }

    /** 供调试的辅助（避免未使用） */
    @SuppressWarnings("unused")
    private List<Long> unusedRange() {
        return LongStream.rangeClosed(0, 0).boxed().toList();
    }
}
