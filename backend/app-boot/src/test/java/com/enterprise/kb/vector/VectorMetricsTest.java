package com.enterprise.kb.vector;

import com.enterprise.kb.document.mapper.KbChunkMapper;
import com.enterprise.kb.vector.config.VectorGcProperties;
import com.enterprise.kb.vector.entity.VectorDeleteDeadLetter;
import com.enterprise.kb.vector.mapper.VectorDeleteDeadLetterMapper;
import com.enterprise.kb.vector.service.VectorDeleteRetryService;
import com.enterprise.kb.vector.service.VectorDeleteService;
import com.enterprise.kb.vector.service.VectorGarbageCollectService;
import com.enterprise.kb.vector.store.VectorGcLockStore;
import com.enterprise.kb.vector.store.VectorStore;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.search.Search;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

/**
 * P2-02 向量一致性指标埋点验收测试（TC-M1～TC-M7）。
 *
 * <p><b>验证口径</b>：所有断言都看 <b>指标增量</b>而不是绝对值——
 * 同一个 Spring 上下文里的计量器是全局累加的，断言绝对值会与执行顺序耦合。</p>
 *
 * <p><b>为什么要真实上下文</b>：埋点价值在于"接进 Micrometer 后能被 Prometheus 抓到"，
 * 因此这里直接用应用上下文里的 {@link MeterRegistry}（生产同一套注册表）验证，
 * 而不是 new 一个 SimpleMeterRegistry 自测自。</p>
 *
 * <p><b>异常用例</b>：GC 异常用例除了断言打点，还断言<b>异常按原样抛出</b>——
 * 埋点只做观测，不能把原有异常吞掉（这是本项目的硬约束）。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest
@DisplayName("P2-02：向量一致性指标埋点")
@org.junit.jupiter.api.Tag("integration")
class VectorMetricsTest {

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private VectorDeleteService vectorDeleteService;

    @Autowired
    private VectorDeleteRetryService vectorDeleteRetryService;

    @Autowired
    private VectorGarbageCollectService garbageCollectService;

    @Autowired
    private VectorGcLockStore lockStore;

    @Autowired
    private VectorGcProperties properties;

    @Autowired
    private VectorDeleteDeadLetterMapper deadLetterMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoSpyBean
    private VectorStore vectorStore;

    @MockitoSpyBean
    private KbChunkMapper chunkMapper;

    // ==================================================================
    // TC-M1：删除成功 → vector_delete_total{result=success} + Timer 有样本
    // ==================================================================

    @Test
    @DisplayName("TC-M1：向量删除成功后 success 计数 +1，且删除耗时有样本")
    void deleteSuccessShouldCountAndRecordDuration() {
        double before = deleteCount("success");
        double timerBefore = timerCount("vector_delete_retry_duration");

        // 对不存在的文档删除是幂等成功：Milvus 按 doc_id 过滤删除，删 0 条也算成功
        assertThat(vectorDeleteService.deleteWithRetry(999_000_001L, 1, 0L)).isNull();

        assertThat(deleteCount("success")).as("success 计数应 +1").isEqualTo(before + 1);
        assertThat(timerCount("vector_delete_retry_duration"))
                .as("删除耗时 Timer 应记录样本").isEqualTo(timerBefore + 1);
    }

    // ==================================================================
    // TC-M2：短重试全失败 → short_retry_fail +1；落死信 → enter_dl +1
    // ==================================================================

    @Test
    @DisplayName("TC-M2：短重试全部失败计 short_retry_fail，转入死信计 enter_dl")
    void shortRetryFailureShouldCountBothFailAndEnterDeadLetter() {
        long docId = 999_000_002L;
        double failBefore = deleteCount("short_retry_fail");
        double dlBefore = deleteCount("enter_dl");
        try {
            doThrow(new RuntimeException("模拟 Milvus 不可用")).when(vectorStore).deleteByDocument(anyLong());

            assertThat(vectorDeleteService.vectorBatchDelete(docId, 1L, List.of(1L, 2L)))
                    .as("短重试失败且已落死信时返回 false").isFalse();

            assertThat(deleteCount("short_retry_fail")).as("short_retry_fail 应 +1").isEqualTo(failBefore + 1);
            assertThat(deleteCount("enter_dl")).as("enter_dl 应 +1").isEqualTo(dlBefore + 1);
            assertThat(deadLetterCount(docId)).as("死信表应有 1 条记录").isEqualTo(1);
        } finally {
            doCallRealMethod().when(vectorStore).deleteByDocument(anyLong());
            purgeDeadLetter(docId);
        }
    }

    // ==================================================================
    // TC-M3：死信补偿三种结果各自打点
    // ==================================================================

    @Test
    @DisplayName("TC-M3：死信补偿成功/失败/归档分别计入 success、fail、archive")
    void deadLetterRetryShouldCountEachOutcome() {
        long successDoc = 999_000_003L;
        long failDoc = 999_000_004L;
        long archiveDoc = 999_000_005L;
        try {
            // 场景 1：向量库可用 → 补偿成功
            insertDeadLetter(successDoc, 5);
            double successBefore = dlCount("success");
            vectorDeleteRetryService.retryPending();
            assertThat(dlCount("success")).as("成功补偿应计入 success").isGreaterThan(successBefore);

            // 场景 2：向量库持续不可用 + 重试上限 1 → 本轮即达上限，计入 archive
            doThrow(new RuntimeException("模拟 Milvus 持续不可用")).when(vectorStore).deleteByDocument(anyLong());
            insertDeadLetter(archiveDoc, 1);
            double archiveBefore = dlCount("archive");
            vectorDeleteRetryService.retryPending();
            assertThat(dlCount("archive")).as("超限应计入 archive").isGreaterThan(archiveBefore);

            // 场景 3：向量库持续不可用 + 重试上限 5 → 本轮失败但未达上限，计入 fail
            insertDeadLetter(failDoc, 5);
            double failBefore = dlCount("fail");
            vectorDeleteRetryService.retryPending();
            assertThat(dlCount("fail")).as("未达上限的失败应计入 fail").isGreaterThan(failBefore);
        } finally {
            doCallRealMethod().when(vectorStore).deleteByDocument(anyLong());
            purgeDeadLetter(successDoc);
            purgeDeadLetter(failDoc);
            purgeDeadLetter(archiveDoc);
        }
    }

    // ==================================================================
    // TC-M4：待重试死信 Gauge 定时刷新（不查库、只读缓存）
    // ==================================================================

    @Test
    @DisplayName("TC-M4：待重试死信 Gauge 由定时刷新更新，且只注册一个实例")
    void pendingDeadLetterGaugeShouldBeRefreshedBySchedule() {
        long docId = 999_000_006L;
        try {
            insertDeadLetter(docId, 5);

            // 主动触发刷新（生产由 @Scheduled 调用同一方法）
            vectorDeleteRetryService.refreshPendingGauge();

            assertThat(gaugeValue().doubleValue())
                    .as("Gauge 应反映库内 status=0 的真实条数")
                    .isGreaterThanOrEqualTo(1.0d);
            assertThat(Search.in(meterRegistry).name("vector_dl_pending_gauge").gauges())
                    .as("同一指标名只应存在一个 Gauge 实例（不得每次刷新都新建）")
                    .hasSize(1);
        } finally {
            purgeDeadLetter(docId);
            vectorDeleteRetryService.refreshPendingGauge();
        }
    }

    // ==================================================================
    // TC-M5：GC 未取到锁 → lock=failed 打点，且不改动数据
    // ==================================================================

    @Test
    @DisplayName("TC-M5：GC 未取得分布式锁时计 lock=failed，且不执行任何清理")
    void gcLockFailedShouldCountAndSkip() {
        String lockKey = properties.getLockKey();
        Optional<String> token = lockStore.tryLock(lockKey, Duration.ofSeconds(30));
        assertThat(token).as("应能抢到锁以模拟其它实例").isPresent();
        try {
            double before = gcRunCount("failed");
            VectorGarbageCollectService.GcResult result = garbageCollectService.gcOrphans();

            assertThat(result.lockAcquired()).isFalse();
            assertThat(gcRunCount("failed")).as("lock=failed 应 +1").isEqualTo(before + 1);
        } finally {
            lockStore.release(lockKey, token.get());
        }
    }

    // ==================================================================
    // TC-M6：GC 正常执行 → lock=acquired、clean_chunk、duration 三类指标
    // ==================================================================

    @Test
    @DisplayName("TC-M6：GC 执行后 acquired 计数 +1、清理切片数累加、耗时有样本")
    void gcAcquiredShouldCountRunCleanAndDuration() {
        long kbId = 999_000_100L;
        long docId = 999_000_101L;
        try {
            seedOrphanChunks(kbId, docId, 3);

            double acquiredBefore = gcRunCount("acquired");
            double cleanBefore = meterCount("vector_gc_clean_chunk_total");
            double timerBefore = timerCount("vector_gc_duration");

            VectorGarbageCollectService.GcResult result = garbageCollectService.gcOrphans();

            assertThat(result.lockAcquired()).as("本轮应取得锁").isTrue();
            assertThat(result.cleanedChunks()).as("至少清理掉本用例造的 3 条孤儿切片").isGreaterThanOrEqualTo(3);
            assertThat(gcRunCount("acquired")).as("lock=acquired 应 +1").isEqualTo(acquiredBefore + 1);
            assertThat(meterCount("vector_gc_clean_chunk_total"))
                    .as("清理切片计数应累加").isGreaterThanOrEqualTo(cleanBefore + 3);
            assertThat(timerCount("vector_gc_duration")).as("GC 耗时应记录样本").isEqualTo(timerBefore + 1);
        } finally {
            purgeOrphanChunks(kbId);
        }
    }

    // ==================================================================
    // TC-M7：GC 异常 → exception 计数 +1，且异常按原样抛出（不被埋点吞掉）
    // ==================================================================

    @Test
    @DisplayName("TC-M7：GC 执行异常时计 exception +1，异常仍按原样抛出")
    void gcExceptionShouldCountAndRethrow() {
        try {
            doThrow(new IllegalStateException("模拟扫描异常")).when(chunkMapper).selectOrphanChunks(anyInt());

            double before = meterCount("vector_gc_exception_total");
            assertThatThrownBy(() -> garbageCollectService.gcOrphans())
                    .as("埋点不得吞掉原有异常")
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("模拟扫描异常");
            assertThat(meterCount("vector_gc_exception_total"))
                    .as("exception 计数应 +1").isEqualTo(before + 1);
        } finally {
            // KbChunkMapper 是接口（JDK 代理），不能用 doCallRealMethod 还原：
            // 改用 doAnswer + callRealMethod，调用期由 spy 委托给真实 Bean
            doAnswer(invocation -> invocation.callRealMethod())
                    .when(chunkMapper).selectOrphanChunks(anyInt());
        }
    }

    // ==================================================================
    // 测试辅助
    // ==================================================================

    /**
     * 读取某个 result 标签下的计数（不存在时返回 0）。
     *
     * @param result 结果标签值
     * @return 计数值
     */
    private double deleteCount(String result) {
        return taggedCount("vector_delete_total", "result", result);
    }

    private double dlCount(String result) {
        return taggedCount("vector_dl_retry_total", "result", result);
    }

    private double gcRunCount(String lockResult) {
        return taggedCount("vector_gc_run_total", "lock", lockResult);
    }

    private double taggedCount(String name, String tagKey, String tagValue) {
        var counter = Search.in(meterRegistry).name(name).tag(tagKey, tagValue).counter();
        return counter == null ? 0d : counter.count();
    }

    private double meterCount(String name) {
        var counter = Search.in(meterRegistry).name(name).counter();
        return counter == null ? 0d : counter.count();
    }

    private double timerCount(String name) {
        var timer = Search.in(meterRegistry).name(name).timer();
        return timer == null ? 0d : timer.count();
    }

    private Number gaugeValue() {
        var gauge = Search.in(meterRegistry).name("vector_dl_pending_gauge").gauge();
        assertThat(gauge).as("待重试死信 Gauge 应已注册").isNotNull();
        return gauge.value();
    }

    /**
     * 插入一条待重试死信。
     *
     * @param docId   文档ID
     * @param maxRetry 最大重试次数
     */
    private void insertDeadLetter(long docId, int maxRetry) {
        VectorDeleteDeadLetter record = new VectorDeleteDeadLetter();
        record.setDocId(docId);
        record.setKbId(999_000_000L);
        record.setChunkIds("1,2,3");
        record.setRetryCount(0);
        record.setMaxRetry(maxRetry);
        record.setStatus(VectorDeleteDeadLetter.STATUS_PENDING);
        record.setErrorMsg("测试注入");
        deadLetterMapper.insert(record);
    }

    private int deadLetterCount(long docId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM kb_vector_delete_dl WHERE doc_id = ?", Integer.class, docId);
        return count == null ? 0 : count;
    }

    private void purgeDeadLetter(long docId) {
        jdbcTemplate.update("DELETE FROM kb_vector_delete_dl WHERE doc_id = ?", docId);
    }

    /**
     * 造一批孤儿切片：知识库 + 已逻辑删除的文档 + 切片行。
     *
     * <p>不需要真实解析与向量：GC 判定只看"切片在、文档不在/已删除"，
     * 而向量删除按 doc_id 过滤，删 0 条同样视为成功。</p>
     *
     * @param kbId  知识库ID
     * @param docId 文档ID
     * @param count 切片条数
     */
    private void seedOrphanChunks(long kbId, long docId, int count) {
        jdbcTemplate.update("INSERT INTO kb_knowledge_base (id, name, owner_id, visibility, doc_count, "
                + "chunk_count, status, deleted) VALUES (?, ?, 1, 0, 0, 0, 1, 0)", kbId, "P2指标-" + kbId);
        jdbcTemplate.update("INSERT INTO kb_document (id, kb_id, file_name, file_size, file_md5, bucket, "
                + "object_key, status, chunk_count, uploader_id, deleted) "
                + "VALUES (?, ?, 'metrics.txt', 1, REPEAT('a', 32), 'kb', 'metrics/key', 2, 0, 1, 1)",
                docId, kbId);
        for (int i = 0; i < count; i++) {
            jdbcTemplate.update("INSERT INTO kb_chunk (id, doc_id, kb_id, chunk_index, content, content_length, "
                    + "char_start, char_end, token_count, vector_status) "
                    + "VALUES (?, ?, ?, ?, 'orphan', 6, 0, 6, 1, 1)", docId * 100 + i, docId, kbId, i);
        }
    }

    private void purgeOrphanChunks(long kbId) {
        jdbcTemplate.update("DELETE FROM kb_chunk WHERE kb_id = ?", kbId);
        jdbcTemplate.update("DELETE FROM kb_document WHERE kb_id = ?", kbId);
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id = ?", kbId);
    }
}
