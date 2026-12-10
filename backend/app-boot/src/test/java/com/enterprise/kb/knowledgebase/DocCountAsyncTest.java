package com.enterprise.kb.knowledgebase;

import com.enterprise.kb.knowledgebase.service.DocCountSyncService;
import com.enterprise.kb.knowledgebase.store.DocCountRedisStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P2-07】知识库文档计数异步化验收测试（TC-C1～TC-C4）。
 *
 * <p><b>改造要点</b>：上传/删除只对 Redis 计数 {@code kb:doc:count:{kbId}} 做 {@code INCRBY}，
 * 不再同步 {@code UPDATE kb_knowledge_base SET doc_count = ...}；
 * {@code DocCountSyncService} 定时按"Redis − 数据库"的差值落库；查询侧优先读 Redis、缺失时降级读数据库。</p>
 *
 * <p><b>判定口径</b>：Redis 为运行期权威值，数据库为最终一致的副本；
 * 测试断言"落库后两者相等"，而不是"任何时刻都相等"。</p>
 *
 * <p>并发用例（TC-C3）需要真实提交，因此本类不使用测试事务，结束时清理知识库、文档与 Redis 键。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest
@AutoConfigureMockMvc
@DisplayName("P2-07：知识库文档计数异步化")
@org.junit.jupiter.api.Tag("integration")
class DocCountAsyncTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private DocCountSyncService docCountSyncService;

    /** 用于 TC-C4 模拟 Redis 计数不可用 */
    @MockitoSpyBean
    private DocCountRedisStore docCountRedisStore;

    // ==================================================================
    // TC-C1：上传 → Redis +1、数据库不变；同步后两者对齐
    // ==================================================================

    @Test
    @DisplayName("TC-C1：上传仅累加 Redis，数据库保持不变；同步任务执行后数据库与 Redis 对齐")
    void uploadShouldOnlyTouchRedisUntilSync() throws Exception {
        String token = login();
        long kbId = createKnowledgeBase(token, uniqueName("TC-C1"));
        try {
            assertThat(redisCount(kbId)).as("新建知识库初始无 Redis 计数").isEmpty();
            assertThat(dbDocCount(kbId)).as("数据库中 doc_count 为 0").isZero();

            upload(token, kbId, "c1.txt", "TC-C1 内容");

            assertThat(redisCount(kbId)).as("上传后 Redis 计数应为 1").contains(1L);
            assertThat(dbDocCount(kbId)).as("上传后数据库 doc_count 必须保持不变（异步化核心）").isZero();
            assertThat(listDocCount(token, kbId)).as("查询接口优先读 Redis，应显示 1").isEqualTo(1);

            int synced = docCountSyncService.syncOnce();

            assertThat(synced).as("本轮应同步至少 1 个知识库").isGreaterThanOrEqualTo(1);
            assertThat(dbDocCount(kbId)).as("同步后数据库与 Redis 对齐").isEqualTo(1);
        } finally {
            purge(kbId);
        }
    }

    // ==================================================================
    // TC-C2：删除 → Redis -1；同步后落库
    // ==================================================================

    @Test
    @DisplayName("TC-C2：删除仅递减 Redis，同步任务执行后数据库计数同步减少")
    void deleteShouldDecrementRedisThenSync() throws Exception {
        String token = login();
        long kbId = createKnowledgeBase(token, uniqueName("TC-C2"));
        try {
            long docId = upload(token, kbId, "c2.txt", "TC-C2 内容");
            docCountSyncService.syncOnce();
            assertThat(dbDocCount(kbId)).as("先同步一次作为基线").isEqualTo(1);

            assertThat(deleteDocument(token, docId)).as("删除应成功").isZero();

            assertThat(redisCount(kbId)).as("删除后 Redis 计数应为 0").contains(0L);
            assertThat(dbDocCount(kbId)).as("删除后数据库仍为旧值（异步）").isEqualTo(1);

            docCountSyncService.syncOnce();

            assertThat(dbDocCount(kbId)).as("同步后数据库归零").isZero();
            assertThat(listDocCount(token, kbId)).as("查询接口显示 0").isZero();
        } finally {
            purge(kbId);
        }
    }

    // ==================================================================
    // TC-C3：并发上传 + 多轮同步，计数不丢不重
    // ==================================================================

    @Test
    @DisplayName("TC-C3：并发上传 Redis 计数准确，多轮同步增量落库且不覆盖丢失")
    void concurrentUploadThenSyncShouldNotLoseIncrement() throws Exception {
        String token = login();
        long kbId = createKnowledgeBase(token, uniqueName("TC-C3"));
        int threads = 8;
        try {
            List<Integer> codes = concurrentUpload(token, kbId, threads);
            assertThat(codes).as("并发上传应全部成功，codes=%s", codes).allMatch(code -> code == 0);
            assertThat(redisCount(kbId)).as("Redis 计数应等于并发数").contains((long) threads);
            assertThat(dbDocCount(kbId)).as("数据库尚未同步").isZero();

            // 第一轮同步落库
            docCountSyncService.syncOnce();
            assertThat(dbDocCount(kbId)).as("第一轮同步后对齐").isEqualTo(threads);

            // 同步之后继续上传，再同步：新增量必须被完整落库（不会被覆盖或丢失）
            upload(token, kbId, "c3-extra.txt", "TC-C3 同步后的新增");
            assertThat(redisCount(kbId)).as("Redis 继续累加").contains((long) threads + 1);
            docCountSyncService.syncOnce();

            assertThat(dbDocCount(kbId)).as("第二轮同步后仍与 Redis 对齐").isEqualTo(threads + 1);
            assertThat(listDocCount(token, kbId)).as("查询接口与 Redis 一致").isEqualTo(threads + 1);

            // 空闲轮次再同步不应改变数值（差值更新具备幂等性）
            docCountSyncService.syncOnce();
            assertThat(dbDocCount(kbId)).as("无增量时同步不改变数值").isEqualTo(threads + 1);
        } finally {
            purge(kbId);
        }
    }

    // ==================================================================
    // TC-C4：Redis 失效 / 计数缺失时降级读数据库
    // ==================================================================

    @Test
    @DisplayName("TC-C4：Redis 计数不可用时，查询接口降级读取数据库 doc_count")
    void queryShouldFallbackToDatabaseWhenRedisUnavailable() throws Exception {
        String token = login();
        long kbId = createKnowledgeBase(token, uniqueName("TC-C4"));
        try {
            upload(token, kbId, "c4.txt", "TC-C4 内容");
            docCountSyncService.syncOnce();
            assertThat(dbDocCount(kbId)).as("数据库已有计数").isEqualTo(1);

            // 模拟 Redis 计数不可用：current() 返回空
            doReturn(Optional.empty()).when(docCountRedisStore).current(kbId);
            try {
                assertThat(listDocCount(token, kbId))
                        .as("Redis 不可用时查询应降级返回数据库值")
                        .isEqualTo(1);
            } finally {
                doCallRealMethod().when(docCountRedisStore).current(anyLong());
            }

            assertThat(listDocCount(token, kbId)).as("恢复后重新走 Redis").isEqualTo(1);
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
        // 创建接口的 data 是知识库对象（含 id）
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

    private int deleteDocument(String token, long docId) throws Exception {
        String body = mockMvc.perform(delete("/api/documents/" + docId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("code").asInt();
    }

    /**
     * 并发上传（内容各异，避免命中秒传）。
     *
     * @param token   令牌
     * @param kbId    知识库ID
     * @param threads 线程数
     * @return 各请求业务码
     * @throws Exception 执行失败
     */
    private List<Integer> concurrentUpload(String token, long kbId, int threads) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>(threads);
        try {
            for (int i = 0; i < threads; i++) {
                final int index = i;
                futures.add(pool.submit(() -> {
                    start.await();
                    String body = mockMvc.perform(multipart("/api/documents/upload/simple")
                                    .file(new MockMultipartFile("file", "c3-" + index + ".txt", "text/plain",
                                            ("TC-C3 并发内容 " + index + " " + System.nanoTime())
                                                    .getBytes(StandardCharsets.UTF_8)))
                                    .param("kbId", String.valueOf(kbId))
                                    .header("Authorization", "Bearer " + token))
                            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
                    return objectMapper.readTree(body).path("code").asInt();
                }));
            }
            start.countDown();
            List<Integer> codes = new ArrayList<>(threads);
            for (Future<Integer> future : futures) {
                codes.add(future.get(30, TimeUnit.SECONDS));
            }
            return codes;
        } finally {
            pool.shutdownNow();
        }
    }

    /** 查询接口返回的 docCount（体现"优先 Redis"的读取链路） */
    private int listDocCount(String token, long kbId) throws Exception {
        String body = mockMvc.perform(get("/api/knowledge-bases")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        for (JsonNode node : objectMapper.readTree(body).path("data")) {
            if (node.path("id").asLong() == kbId) {
                return node.path("docCount").asInt();
            }
        }
        return -1;
    }

    private Optional<Long> redisCount(long kbId) {
        return docCountRedisStore.current(kbId);
    }

    private int dbDocCount(long kbId) {
        Integer value = jdbcTemplate.queryForObject(
                "SELECT doc_count FROM kb_knowledge_base WHERE id = ?", Integer.class, kbId);
        return value == null ? -1 : value;
    }

    /** 清理：文档与切片物理删除、Redis 计数键删除 */
    private void purge(long kbId) {
        jdbcTemplate.update("DELETE FROM kb_chunk WHERE doc_id IN (SELECT id FROM kb_document WHERE kb_id = ?)", kbId);
        jdbcTemplate.update("DELETE FROM kb_document WHERE kb_id = ?", kbId);
        jdbcTemplate.update("DELETE FROM kb_member WHERE kb_id = ?", kbId);
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id = ?", kbId);
        try {
            redisTemplate.delete(DocCountRedisStore.COUNT_KEY_PREFIX + kbId);
        } catch (Exception ignored) {
            // 清理失败不影响断言
        }
    }
}
