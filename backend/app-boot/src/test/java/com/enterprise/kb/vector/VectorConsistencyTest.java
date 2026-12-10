package com.enterprise.kb.vector;

import com.enterprise.kb.vector.config.VectorGcProperties;
import com.enterprise.kb.vector.service.VectorDeleteRetryService;
import com.enterprise.kb.vector.service.VectorGarbageCollectService;
import com.enterprise.kb.vector.store.VectorGcLockStore;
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
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * P2-01 向量一致性验收测试（TC1～TC5）。
 *
 * <p><b>要解决的问题</b>：MySQL 与 Milvus 是两套系统，删除只能两段式。
 * ① 删除时 Milvus 不可用会让已删除文档的向量永久残留（旧实现只记日志）；
 * ② 解析进程被杀会留下"切片在向量库里、文档却没状态"的孤儿分片。</p>
 *
 * <p><b>修复</b>：向量删除统一走 {@code VectorDeleteService}（短重试 + 失败落死信），
 * 死信由 {@code VectorDeleteRetryService} 退避补偿、超限归档；
 * 孤儿分片由 {@code VectorGarbageCollectService} 定时巡检，
 * 两者都带 Redis 分布式锁以保证集群内单实例执行。</p>
 *
 * <p><b>判定基准</b>：以 MySQL 为唯一事实来源 —— 向量库里"没有任何存活文档引用的向量"
 * 就是脏数据，用 {@code vectorStore.count()} 的增量衡量。</p>
 *
 * <p><b>事务说明</b>：涉及真实的解析、Milvus 调用与定时任务方法调用，
 * 因此本类不使用测试事务，结束时物理清理测试数据。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest
@AutoConfigureMockMvc
@DisplayName("P2-01：向量一致性（孤儿回收 + 删除补偿 + 多实例锁）")
@org.junit.jupiter.api.Tag("integration")
class VectorConsistencyTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private VectorGarbageCollectService garbageCollectService;

    @Autowired
    private VectorDeleteRetryService retryService;

    @Autowired
    private VectorGcLockStore lockStore;

    @Autowired
    private VectorGcProperties properties;

    /** 用 Spy 注入 Milvus 故障（默认走真实实现，仅在 TC2/TC5 中临时打桩） */
    @MockitoSpyBean
    private VectorStore vectorStore;

    // ==================================================================
    // TC1：正常删除 → MySQL / Milvus 双删除一致，无死信
    // ==================================================================

    @Test
    @DisplayName("TC1：正常删除后向量与切片都被清理，且不产生死信")
    void normalDeleteShouldKeepBothSidesConsistent() throws Exception {
        String token = login("admin", "123456");
        long baseline = vectorStore.count();
        long kbId = createKnowledgeBase(token, uniqueName("TC1一致性"));
        try {
            long docId = uploadAndParse(token, kbId, "tc1.txt");
            long afterParse = vectorStore.count();
            assertThat(afterParse).as("解析后向量数应增加").isGreaterThan(baseline);
            assertThat(chunkCount(docId)).as("解析后应有切片").isGreaterThan(0);

            assertThat(deleteDocument(token, docId)).as("删除应成功").isZero();

            assertThat(chunkCount(docId)).as("切片应被物理删除").isZero();
            assertThat(deadLetterCount(docId)).as("不应产生死信").isZero();
            assertThat(vectorStore.count()).as("向量数应回到删除前基线").isEqualTo(baseline);
        } finally {
            purge(kbId);
        }
    }

    // ==================================================================
    // TC2：Milvus 临时故障 → 落死信 → 恢复后自动补偿成功
    // ==================================================================

    @Test
    @DisplayName("TC2：Milvus 故障时删除仍成功且落死信，恢复后补偿自动清理成功")
    void milvusFailureShouldBeCompensatedAfterRecovery() throws Exception {
        String token = login("admin", "123456");
        long baseline = vectorStore.count();
        long kbId = createKnowledgeBase(token, uniqueName("TC2补偿"));
        try {
            long docId = uploadAndParse(token, kbId, "tc2.txt");
            assertThat(vectorStore.count()).isGreaterThan(baseline);

            // 注入持续故障：短重试（3 次）全部失败 → 必须落死信，而不是消失在日志里
            doThrow(new RuntimeException("模拟 Milvus 暂时不可用")).when(vectorStore).deleteByDocument(anyLong());

            assertThat(deleteDocument(token, docId))
                    .as("向量库故障不能影响用户删除（MySQL 侧已提交）")
                    .isZero();
            assertThat(chunkCount(docId)).as("切片随文档一起删除").isZero();
            assertThat(deadLetterCount(docId)).as("应产生 1 条待重试死信").isEqualTo(1);
            assertThat(deadLetterStatus(docId)).as("死信状态应为待重试(0)").isZero();

            // 恢复向量库并执行补偿：应清理成功且死信转为成功
            doCallRealMethod().when(vectorStore).deleteByDocument(anyLong());
            int handled = retryService.retryPending();

            assertThat(handled).as("本轮应处理到死信").isGreaterThanOrEqualTo(1);
            assertThat(deadLetterStatus(docId)).as("死信应转为成功(1)").isEqualTo(1);
            assertThat(vectorStore.count()).as("补偿后向量数回到基线").isEqualTo(baseline);
        } finally {
            doCallRealMethod().when(vectorStore).deleteByDocument(anyLong());
            purge(kbId);
        }
    }

    // ==================================================================
    // TC3：进程中断产生孤儿 chunk → GC 自动清扫干净
    // ==================================================================

    @Test
    @DisplayName("TC3：文档已删但切片残留（进程中断场景）→ GC 自动清扫向量与切片")
    void garbageCollectShouldCleanOrphanChunks() throws Exception {
        String token = login("admin", "123456");
        long baseline = vectorStore.count();
        long kbId = createKnowledgeBase(token, uniqueName("TC3孤儿"));
        try {
            long docId = uploadAndParse(token, kbId, "tc3.txt");
            assertThat(vectorStore.count()).isGreaterThan(baseline);
            int chunks = chunkCount(docId);
            assertThat(chunks).isGreaterThan(0);

            // 模拟"进程在回写状态前被杀"：直接把文档置为逻辑删除，切片与向量都留在原处
            jdbcTemplate.update("UPDATE kb_document SET deleted = 1 WHERE id = ?", docId);

            assertThat(chunkCount(docId)).as("此时切片仍是孤儿状态").isEqualTo(chunks);

            VectorGarbageCollectService.GcResult result = garbageCollectService.gcOrphans();

            assertThat(result.lockAcquired()).as("应取得 GC 锁").isTrue();
            assertThat(result.cleanedDocuments()).as("至少清理 1 篇孤儿文档").isGreaterThanOrEqualTo(1);
            assertThat(chunkCount(docId)).as("孤儿切片应被物理删除").isZero();
            assertThat(vectorStore.count()).as("孤儿向量应被清理，回到基线").isEqualTo(baseline);
        } finally {
            purge(kbId);
        }
    }

    // ==================================================================
    // TC4：多实例部署 → 分布式锁保证同一轮只执行一次
    // ==================================================================

    @Test
    @DisplayName("TC4：其它实例持锁时 GC 直接跳过，释放后可正常执行（集群单实例语义）")
    void garbageCollectShouldRespectDistributedLock() throws Exception {
        String token = login("admin", "123456");
        long baseline = vectorStore.count();
        long kbId = createKnowledgeBase(token, uniqueName("TC4多实例"));
        try {
            long docId = uploadAndParse(token, kbId, "tc4.txt");
            jdbcTemplate.update("UPDATE kb_document SET deleted = 1 WHERE id = ?", docId);
            int chunks = chunkCount(docId);
            assertThat(chunks).isGreaterThan(0);

            // 模拟"另一个实例正在清扫"：自己先把同一把锁抢住
            Optional<String> otherInstanceToken = lockStore.tryLock(properties.getLockKey(),
                    Duration.ofSeconds(Math.max(5L, properties.getLockTtlSeconds())));
            assertThat(otherInstanceToken).as("测试应能抢到锁以模拟其它实例").isPresent();
            try {
                VectorGarbageCollectService.GcResult skipped = garbageCollectService.gcOrphans();
                assertThat(skipped.lockAcquired()).as("持锁期间本实例必须跳过，不得重复清扫").isFalse();
                assertThat(skipped.cleanedChunks()).isZero();
                assertThat(chunkCount(docId)).as("被跳过的轮次不得改动孤儿切片").isEqualTo(chunks);
                assertThat(vectorStore.count()).as("被跳过的轮次不得删除向量").isGreaterThan(baseline);
            } finally {
                lockStore.release(properties.getLockKey(), otherInstanceToken.get());
            }

            // 锁释放后，同一个方法应能正常清扫（证明锁可释放、不会永久互斥）
            VectorGarbageCollectService.GcResult executed = garbageCollectService.gcOrphans();
            assertThat(executed.lockAcquired()).as("锁释放后应执行清扫").isTrue();
            assertThat(chunkCount(docId)).as("孤儿切片被清理").isZero();
            assertThat(vectorStore.count()).as("向量回到基线").isEqualTo(baseline);
        } finally {
            purge(kbId);
        }
    }

    // ==================================================================
    // TC5：死信超过最大重试次数 → 自动归档，停止重试
    // ==================================================================

    @Test
    @DisplayName("TC5：死信重试超过上限应归档（状态 2）并保留现场")
    void deadLetterShouldBeArchivedAfterMaxRetry() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, uniqueName("TC5归档"));
        try {
            long docId = uploadAndParse(token, kbId, "tc5.txt");
            // 死信最大重试次数置 1：本轮补偿失败后即达上限
            jdbcTemplate.update("UPDATE kb_document SET deleted = 1 WHERE id = ?", docId);
            int chunks = chunkCount(docId);
            assertThat(chunks).isGreaterThan(0);

            doThrow(new RuntimeException("模拟 Milvus 持续不可用")).when(vectorStore).deleteByDocument(anyLong());
            try {
                VectorGarbageCollectService.GcResult gc = garbageCollectService.gcOrphans();
                assertThat(gc.failedDocuments()).as("向量删除失败应计入失败文档数").isGreaterThanOrEqualTo(1);
                assertThat(deadLetterCount(docId)).as("失败后应产生死信").isEqualTo(1);
                assertThat(chunkCount(docId)).as("失败时不得删除切片（切片是后续继续清扫的依据）").isEqualTo(chunks);

                jdbcTemplate.update("UPDATE kb_vector_delete_dl SET max_retry = 1 WHERE doc_id = ?", docId);
                retryService.retryPending();

                assertThat(deadLetterStatus(docId)).as("超过上限应归档(2)").isEqualTo(2);
                assertThat(deadLetterError(docId)).as("归档应保留失败现场").contains("已归档");
                assertThat(deadLetterRetryCount(docId)).as("归档时重试次数应为 1").isEqualTo(1);
            } finally {
                doCallRealMethod().when(vectorStore).deleteByDocument(anyLong());
            }
        } finally {
            purge(kbId);
        }
    }

    // ==================================================================
    // 测试辅助
    // ==================================================================

    /**
     * 唯一名称。
     *
     * @param prefix 前缀
     * @return 名称
     */
    private String uniqueName(String prefix) {
        return prefix + "-" + System.nanoTime();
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

    /**
     * 创建知识库。
     *
     * @param token 令牌
     * @param name  名称
     * @return 知识库ID
     * @throws Exception 请求失败
     */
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

    /**
     * 上传并等待解析完成（切片已向量化）。
     *
     * @param token    令牌
     * @param kbId     知识库ID
     * @param fileName 文件名
     * @return 文档ID
     * @throws Exception 请求失败或解析超时
     */
    private long uploadAndParse(String token, long kbId, String fileName) throws Exception {
        String content = "向量一致性测试内容 " + fileName + " " + System.nanoTime();
        String body = mockMvc.perform(multipart("/api/documents/upload/simple")
                        .file(new MockMultipartFile("file", fileName, "text/plain",
                                content.getBytes(StandardCharsets.UTF_8)))
                        .param("kbId", String.valueOf(kbId))
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode node = objectMapper.readTree(body);
        long docId = node.path("data").path("id").asLong();

        mockMvc.perform(post("/api/documents/" + docId + "/parse")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());

        // 先等解析落库（此时才有切片），再触发向量化——顺序反了会让向量化任务空转
        waitForParsed(docId);
        mockMvc.perform(post("/api/vector/documents/" + docId + "/vectorize")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
        waitForVectorized(docId);
        return docId;
    }

    /**
     * 等待解析落库完成（文档状态为成功，且已有切片）。
     *
     * @param docId 文档ID
     * @throws InterruptedException 等待被中断
     */
    private void waitForParsed(long docId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 60_000L;
        while (System.currentTimeMillis() < deadline) {
            Integer status = jdbcTemplate.queryForObject(
                    "SELECT status FROM kb_document WHERE id = ?", Integer.class, docId);
            if (status != null && status == 2 && chunkCount(docId) > 0) {
                return;
            }
            Thread.sleep(300L);
        }
        throw new IllegalStateException("等待解析完成超时 | documentId=" + docId
                + " | docStatus=" + docStatus(docId) + " | chunks=" + chunkCount(docId));
    }

    /**
     * 等待切片向量化完成（至少一条切片 vector_status=1）。
     *
     * @param docId 文档ID
     * @throws InterruptedException 等待被中断
     */
    private void waitForVectorized(long docId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 60_000L;
        while (System.currentTimeMillis() < deadline) {
            if (vectorizedChunkCount(docId) > 0) {
                return;
            }
            Thread.sleep(300L);
        }
        throw new IllegalStateException("等待向量化完成超时 | documentId=" + docId
                + " | chunks=" + chunkCount(docId) + " | vectorized=" + vectorizedChunkCount(docId)
                + " | vectorStatus=" + vectorStatusSummary(docId));
    }

    /**
     * 向量化状态汇总（用于超时诊断）。
     *
     * @param docId 文档ID
     * @return 形如 {@code 0:2,2:1} 的分布
     */
    private String vectorStatusSummary(long docId) {
        return String.valueOf(jdbcTemplate.queryForList(
                "SELECT CONCAT(vector_status, ':', COUNT(1)) FROM kb_chunk WHERE doc_id = ? "
                        + "GROUP BY vector_status ORDER BY vector_status", String.class, docId));
    }

    private int docStatus(long docId) {
        return count("SELECT status FROM kb_document WHERE id = ?", docId);
    }

    /**
     * 删除文档。
     *
     * @param token 令牌
     * @param docId 文档ID
     * @return 业务码
     * @throws Exception 请求失败
     */
    private int deleteDocument(String token, long docId) throws Exception {
        String body = mockMvc.perform(delete("/api/documents/" + docId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("code").asInt();
    }

    private int chunkCount(long docId) {
        return count("SELECT COUNT(1) FROM kb_chunk WHERE doc_id = ?", docId);
    }

    private int vectorizedChunkCount(long docId) {
        return count("SELECT COUNT(1) FROM kb_chunk WHERE doc_id = ? AND vector_status = 1", docId);
    }

    private int deadLetterCount(long docId) {
        return count("SELECT COUNT(1) FROM kb_vector_delete_dl WHERE doc_id = ?", docId);
    }

    private int deadLetterStatus(long docId) {
        return count("SELECT status FROM kb_vector_delete_dl WHERE doc_id = ? ORDER BY id LIMIT 1", docId);
    }

    private int deadLetterRetryCount(long docId) {
        return count("SELECT retry_count FROM kb_vector_delete_dl WHERE doc_id = ? ORDER BY id LIMIT 1", docId);
    }

    private String deadLetterError(long docId) {
        return jdbcTemplate.queryForObject(
                "SELECT error_msg FROM kb_vector_delete_dl WHERE doc_id = ? ORDER BY id LIMIT 1", String.class, docId);
    }

    /**
     * 物理清理测试数据（含死信）。
     *
     * @param kbId 知识库ID
     */
    private void purge(long kbId) {
        jdbcTemplate.update("DELETE FROM kb_vector_delete_dl WHERE kb_id = ?", kbId);
        jdbcTemplate.update("DELETE FROM kb_vector_delete_dl WHERE doc_id IN "
                + "(SELECT id FROM kb_document WHERE kb_id = ?)", kbId);
        jdbcTemplate.update("DELETE FROM kb_chunk WHERE kb_id = ?", kbId);
        jdbcTemplate.update("DELETE FROM kb_document WHERE kb_id = ?", kbId);
        jdbcTemplate.update("DELETE FROM kb_member WHERE kb_id = ?", kbId);
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id = ?", kbId);
    }

    /**
     * 查询单个计数或状态值。
     *
     * @param sql  查询 SQL
     * @param args 参数
     * @return 结果值，查询不到返回 -1
     */
    private int count(String sql, Object... args) {
        try {
            Integer value = jdbcTemplate.queryForObject(sql, Integer.class, args);
            return value == null ? -1 : value;
        } catch (Exception ex) {
            return -1;
        }
    }
}
