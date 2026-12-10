package com.enterprise.kb.document;

import com.enterprise.kb.document.chunk.TextChunk;
import com.enterprise.kb.document.chunk.TextChunker;
import com.enterprise.kb.document.entity.KbChunk;
import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.mapper.KbChunkMapper;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.document.parser.TextNormalizer;
import com.enterprise.kb.document.service.DocumentParsePersistence;
import com.enterprise.kb.infrastructure.db.BatchWriteProperties;
import com.enterprise.kb.infrastructure.db.DeadlockRetryExecutor;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 切片批量 UPSERT 集成测试（R-33，真实 MySQL，不 mock）。
 *
 * <p>批量写入最容易出问题的地方不是"写得快不快"，而是<b>写对没写对</b>：
 * 批次拆分是否丢数据、重复解析是否产生重复行、旧切片是否被清干净、
 * 字符偏移与向量状态是否原样落库。这里用真实数据库逐条守住这些不变式。</p>
 *
 * <p>测试自建 {@code kb_document} 行与切片数据，结束时物理清理，不依赖初始化数据、
 * 也不污染其他用例；不创建知识库行（切片表没有外键约束，kb_id 只是冗余检索字段）。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@org.junit.jupiter.api.Tag("integration")
class ChunkBatchUpsertIntegrationTest {

    /** 测试专用知识库ID（不落 kb_knowledge_base，避免与初始数据/唯一键纠缠） */
    private static final long TEST_KB_ID = 9_000_000_000_000_001L;

    @Autowired
    private DocumentParsePersistence persistence;

    @Autowired
    private KbDocumentMapper documentMapper;

    @Autowired
    private KbChunkMapper chunkMapper;

    @Autowired
    private TextChunker textChunker;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DeadlockRetryExecutor deadlockRetryExecutor;

    @Autowired
    private PlatformTransactionManager transactionManager;

    /** 真实生效的批次大小（读取 kb.db.batch.chunk-size，避免测试里再写死一份） */
    @Autowired
    private BatchWriteProperties batchWriteProperties;

    /** 当前用例的文档 */
    private KbDocument document;

    /** 本用例创建的全部文档ID（含极端场景额外创建的两条），用于逐条清理 */
    private final List<Long> createdDocumentIds = new ArrayList<>();

    private TransactionTemplate transactionTemplate;

    @BeforeEach
    void prepareDocument() {
        transactionTemplate = new TransactionTemplate(transactionManager);
        document = newDocument("batch-upsert-it.txt");
    }

    @AfterEach
    void cleanUpDocuments() {
        for (Long documentId : createdDocumentIds) {
            jdbcTemplate.update("DELETE FROM kb_chunk WHERE doc_id = ?", documentId);
            jdbcTemplate.update("DELETE FROM kb_document WHERE id = ?", documentId);
        }
        createdDocumentIds.clear();
    }

    @Test
    @DisplayName("批量落库内容正确：字符偏移、正文、向量状态、文档关联与切片器输出完全一致")
    void shouldPersistChunkFieldsExactlyAsChunked() {
        String normalized = TextNormalizer.normalize(longArticle(60));
        List<TextChunk> chunks = textChunker.chunk(normalized);
        assertThat(chunks).as("夹具应产生多个切片").hasSizeGreaterThan(2);

        int written = persistence.replaceChunksAndMarkSuccess(document, chunks);

        assertThat(written).isEqualTo(chunks.size());
        List<KbChunk> stored = loadChunks(document.getId());
        assertThat(stored).hasSize(chunks.size());

        for (int i = 0; i < chunks.size(); i++) {
            TextChunk expected = chunks.get(i);
            KbChunk actual = stored.get(i);
            assertThat(actual.getChunkIndex()).isEqualTo(expected.index());
            assertThat(actual.getContent()).isEqualTo(expected.content());
            assertThat(actual.getContentLength()).isEqualTo(expected.content().length());
            assertThat(actual.getCharStart()).isEqualTo(expected.charStart());
            assertThat(actual.getCharEnd()).isEqualTo(expected.charEnd());
            assertThat(actual.getTokenCount()).isEqualTo(expected.tokenCount());
            assertThat(actual.getVectorStatus()).isEqualTo(KbChunk.VECTOR_STATUS_PENDING);
            assertThat(actual.getDocId()).isEqualTo(document.getId());
            assertThat(actual.getKbId()).isEqualTo(TEST_KB_ID);
            assertThat(actual.getId()).as("批量 SQL 也必须补齐雪花主键").isNotNull();
            assertThat(actual.getCreateTime()).as("审计字段由 MetaObjectHandler 填充").isNotNull();
            // R-33 硬性约束：写入前后 charStart/charEnd 语义不变 —— 溯源能力的基础不变式
            assertThat(normalized.substring(actual.getCharStart(), actual.getCharEnd()))
                    .as("第 %d 个切片的 [charStart, charEnd) 必须仍能切回正文", i)
                    .isEqualTo(actual.getContent());
        }
    }

    @Test
    @DisplayName("幂等：同一批切片重复落库不产生重复行、内容不漂移，主键整批更换")
    void shouldBeIdempotentOnRepeatedWrite() {
        List<TextChunk> chunks = syntheticChunks(37);

        persistence.replaceChunksAndMarkSuccess(document, chunks);
        Set<Long> firstIds = loadChunks(document.getId()).stream()
                .map(KbChunk::getId).collect(Collectors.toSet());

        // 第二次写入完全相同的内容：走 UPSERT，重复写入不应报错、不应产生重复行
        persistence.replaceChunksAndMarkSuccess(document, chunks);
        List<KbChunk> second = loadChunks(document.getId());
        Set<Long> secondIds = second.stream().map(KbChunk::getId).collect(Collectors.toSet());

        assertThat(second).hasSize(chunks.size());
        assertThat(countDistinctChunkIndex(document.getId())).isEqualTo(chunks.size());
        for (KbChunk chunk : second) {
            assertThat(chunk.getContent()).isEqualTo(chunks.get(chunk.getChunkIndex()).content());
            assertThat(chunk.getCharStart()).isEqualTo(chunks.get(chunk.getChunkIndex()).charStart());
            assertThat(chunk.getCharEnd()).isEqualTo(chunks.get(chunk.getChunkIndex()).charEnd());
        }
        assertThat(secondIds).as("重新解析仍是整批物理替换：切片ID会全部换新").isNotEqualTo(firstIds);
        assertThat(secondIds).hasSize(chunks.size());
    }

    @Test
    @DisplayName("清理语义保留：切片变少时旧切片被删干净，不残留孤儿行")
    void shouldRemoveStaleChunksWhenChunkCountShrinks() {
        persistence.replaceChunksAndMarkSuccess(document, syntheticChunks(8));
        assertThat(loadChunks(document.getId())).hasSize(8);

        persistence.replaceChunksAndMarkSuccess(document, syntheticChunks(3));

        List<KbChunk> remaining = loadChunks(document.getId());
        assertThat(remaining).hasSize(3);
        assertThat(remaining).extracting(KbChunk::getChunkIndex).containsExactly(0, 1, 2);
        assertThat(countChunksWithIndexAtLeast(document.getId(), 3))
                .as("「先删旧切片」语义不能丢：第 3 条之后的旧切片必须已被物理删除")
                .isZero();
    }

    @Test
    @DisplayName("分批边界：超过单批上限时全部落库，无丢失无重复")
    void shouldPersistAllItemsAcrossMultipleBatches() {
        int batchSize = batchWriteProperties.getChunkSize();
        List<TextChunk> chunks = syntheticChunks(batchSize * 2 + 5);

        persistence.replaceChunksAndMarkSuccess(document, chunks);

        List<KbChunk> stored = loadChunks(document.getId());
        assertThat(stored).hasSize(chunks.size());
        assertThat(countDistinctChunkIndex(document.getId())).isEqualTo(chunks.size());
        assertThat(stored).extracting(KbChunk::getChunkIndex)
                .containsExactlyElementsOf(IntStream.range(0, chunks.size()).boxed().toList());
        assertThat(stored.get(stored.size() - 1).getCharEnd())
                .isEqualTo(chunks.get(chunks.size() - 1).charEnd());
    }

    @Test
    @DisplayName("文档状态同步：chunk_count 与实际行数一致，error_msg 被清空")
    void shouldUpdateDocumentStateConsistently() {
        List<TextChunk> chunks = syntheticChunks(12);

        persistence.replaceChunksAndMarkSuccess(document, chunks);

        KbDocument reloaded = documentMapper.selectById(document.getId());
        assertThat(reloaded.getStatus()).isEqualTo(KbDocument.STATUS_SUCCESS);
        assertThat(reloaded.getChunkCount()).isEqualTo(chunks.size());
        assertThat(reloaded.getErrorMsg()).isNull();
        assertThat(countChunks(document.getId())).isEqualTo(chunks.size());
    }

    @Test
    @DisplayName("并发写入同一文档：UPSERT + 死锁重试兜底保证最终行数正确、无重复键异常")
    void shouldStayIdempotentUnderConcurrentWrites() {
        List<TextChunk> chunks = syntheticChunks(40);
        AtomicInteger deadlockRetries = new AtomicInteger();

        Runnable write = () -> deadlockRetryExecutor.execute("集成测试：并发批量落库", () -> {
            try {
                return persistence.replaceChunksAndMarkSuccess(document, chunks);
            } catch (RuntimeException ex) {
                if (DeadlockRetryExecutor.isDeadlock(ex)) {
                    deadlockRetries.incrementAndGet();
                }
                throw ex;
            }
        });

        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread first = new Thread(() -> {
            try {
                write.run();
            } catch (Throwable ex) {
                failure.compareAndSet(null, ex);
            }
        }, "batch-upsert-a");
        Thread second = new Thread(() -> {
            try {
                write.run();
            } catch (Throwable ex) {
                failure.compareAndSet(null, ex);
            }
        }, "batch-upsert-b");
        first.start();
        second.start();
        join(first);
        join(second);

        assertThat(failure.get())
                .as("并发写入同一文档不应以异常收场（死锁由 R-22 重试吸收；实测死锁次数=%s）",
                        deadlockRetries.get())
                .isNull();
        List<KbChunk> stored = loadChunks(document.getId());
        assertThat(stored).hasSize(chunks.size());
        assertThat(countDistinctChunkIndex(document.getId()))
                .as("唯一键 uk_chunk_doc_index 保证同一 (doc_id, chunk_index) 只有一行")
                .isEqualTo(chunks.size());
        for (KbChunk chunk : stored) {
            assertThat(chunk.getContent()).isEqualTo(chunks.get(chunk.getChunkIndex()).content());
        }
    }

    @Test
    @DisplayName("★极端场景兜底不失效：真实制造 1213 死锁，R-22 重试仍能补偿批量写入")
    void shouldStillRecoverFromRealDeadlockUnderBatchWrite() throws Exception {
        // 复刻 R-22 观测到的锁环形态，但把插入换成 R-33 的批量 UPSERT：
        // 两条「先删后插」写事务都用栅栏钉死时序 —— 双方先各自持有
        // uk_chunk_doc_index 尾部间隙锁（DELETE 无匹配行时的间隙锁），
        // 再同时批量 UPSERT，于是都要在对方持锁的间隙里申请插入意向锁 → 成环 → 1213。
        // 目的：证明"改成批量写入之后，R-22 的兜底重试依然能接住死锁"（兜底不失效）。
        KbDocument first = newDocument("extreme-a.txt");
        KbDocument second = newDocument("extreme-b.txt");
        List<TextChunk> firstChunks = syntheticChunks(20);
        List<TextChunk> secondChunks = syntheticChunks(20);

        CyclicBarrier bothDeleted = new CyclicBarrier(2);
        AtomicInteger deadlocks = new AtomicInteger();
        AtomicInteger totalAttempts = new AtomicInteger();
        AtomicReference<Throwable> failure = new AtomicReference<>();

        Thread threadA = new Thread(() -> writeBatchInOwnTransaction(
                first, firstChunks, bothDeleted, deadlocks, totalAttempts, failure), "extreme-batch-a");
        Thread threadB = new Thread(() -> writeBatchInOwnTransaction(
                second, secondChunks, bothDeleted, deadlocks, totalAttempts, failure), "extreme-batch-b");
        threadA.start();
        threadB.start();
        join(threadA);
        join(threadB);

        assertThat(failure.get())
                .as("死锁应被 R-22 重试吸收（实测死锁次数=%s，总尝试=%s）",
                        deadlocks.get(), totalAttempts.get())
                .isNull();
        assertThat(deadlocks.get())
                .as("该场景应能确定性复现真实死锁；若为 0 说明栅栏时序未对齐，需要检查夹具")
                .isGreaterThanOrEqualTo(1);
        assertThat(totalAttempts.get())
                .as("牺牲者必然重试，总尝试次数应大于并发事务数")
                .isGreaterThan(2);
        assertThat(loadChunks(first.getId())).hasSize(firstChunks.size());
        assertThat(loadChunks(second.getId())).hasSize(secondChunks.size());
        assertThat(countDistinctChunkIndex(first.getId())).isEqualTo(firstChunks.size());
        assertThat(countDistinctChunkIndex(second.getId())).isEqualTo(secondChunks.size());
    }

    // ------------------------------------------------------------------
    // 夹具与查询辅助
    // ------------------------------------------------------------------

    /** 在独立事务里执行一次「先删后插」批量写，并按 own-attempt 决定是否参与栅栏对齐 */
    private void writeBatchInOwnTransaction(KbDocument doc, List<TextChunk> chunks, CyclicBarrier barrier,
                                           AtomicInteger deadlocks, AtomicInteger totalAttempts,
                                           AtomicReference<Throwable> failure) {
        AtomicInteger ownAttempts = new AtomicInteger();
        try {
            deadlockRetryExecutor.execute("集成测试：极端并发批量落库 docId=" + doc.getId(), () -> {
                int attempt = ownAttempts.incrementAndGet();
                totalAttempts.incrementAndGet();
                try {
                    transactionTemplate.executeWithoutResult(status -> {
                        jdbcTemplate.update("DELETE FROM kb_chunk WHERE doc_id = ?", doc.getId());
                        if (attempt == 1) {
                            awaitBarrier(barrier);
                        }
                        chunkMapper.upsertBatch(entitiesFor(doc, chunks));
                        jdbcTemplate.update("UPDATE kb_document SET status = 2, chunk_count = ? WHERE id = ?",
                                chunks.size(), doc.getId());
                    });
                } catch (RuntimeException ex) {
                    if (DeadlockRetryExecutor.isDeadlock(ex)) {
                        deadlocks.incrementAndGet();
                    }
                    throw ex;
                }
                return null;
            });
        } catch (Throwable ex) {
            failure.compareAndSet(null, ex);
        }
    }

    private void awaitBarrier(CyclicBarrier barrier) {
        try {
            barrier.await(15, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待并发时序对齐被中断", ex);
        } catch (BrokenBarrierException | TimeoutException ex) {
            throw new IllegalStateException("等待并发时序对齐失败，锁环无法确定性复现", ex);
        }
    }

    /** 构造可直接交给批量 UPSERT 的实体（补齐主键与 NOT NULL 的审计时间列） */
    private List<KbChunk> entitiesFor(KbDocument doc, List<TextChunk> chunks) {
        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        List<KbChunk> entities = new ArrayList<>(chunks.size());
        for (TextChunk chunk : chunks) {
            KbChunk entity = new KbChunk();
            entity.setId(IdWorker.getId());
            entity.setDocId(doc.getId());
            entity.setKbId(doc.getKbId());
            entity.setChunkIndex(chunk.index());
            entity.setContent(chunk.content());
            entity.setContentLength(chunk.contentLength());
            entity.setCharStart(chunk.charStart());
            entity.setCharEnd(chunk.charEnd());
            entity.setTokenCount(chunk.tokenCount());
            entity.setVectorStatus(KbChunk.VECTOR_STATUS_PENDING);
            entity.setCreateTime(now);
            entity.setUpdateTime(now);
            entity.setCreateBy(1L);
            entity.setUpdateBy(1L);
            entities.add(entity);
        }
        return entities;
    }

    /** 新建一条测试文档（不走持久层，避免与批量写语义混淆） */
    private KbDocument newDocument(String fileName) {
        KbDocument created = new KbDocument();
        created.setKbId(TEST_KB_ID);
        created.setFileName(fileName);
        created.setFileExt("txt");
        created.setContentType("text/plain");
        created.setFileSize(0L);
        created.setFileMd5("11111111111111111111111111111111");
        created.setBucket("kb-documents-test");
        created.setObjectKey("kb/" + TEST_KB_ID + "/" + fileName);
        created.setStatus(KbDocument.STATUS_PARSING);
        created.setChunkCount(0);
        created.setUploaderId(1L);
        documentMapper.insert(created);
        createdDocumentIds.add(created.getId());
        return created;
    }

    /** 构造一段足够长的正文，交给真实切片器切成多片 */
    private String longArticle(int repetitions) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < repetitions; i++) {
            text.append("第 ").append(i).append(" 条 员工手册条目：年假需提前三个工作日在系统中提交申请，")
                    .append("由部门负责人审批；病假需提供二级以上医院证明；全年累计不超过 30 天。\n");
        }
        return text.toString();
    }

    /** 直接构造切片（字符偏移与拼接后的正文严格一致），用于批次边界与幂等用例 */
    private List<TextChunk> syntheticChunks(int count) {
        List<TextChunk> chunks = new ArrayList<>(count);
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < count; i++) {
            String content = "第 " + i + " 段 员工手册条目：年假需提前三个工作日申请，病假需提供医院证明。";
            int start = text.length();
            text.append(content);
            chunks.add(new TextChunk(i, content, start, text.length(), content.length()));
        }
        return chunks;
    }

    private List<KbChunk> loadChunks(Long documentId) {
        return chunkMapper.selectList(Wrappers.<KbChunk>lambdaQuery()
                .eq(KbChunk::getDocId, documentId)
                .orderByAsc(KbChunk::getChunkIndex));
    }

    private int countChunks(Long documentId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM kb_chunk WHERE doc_id = ?", Integer.class, documentId);
    }

    private int countDistinctChunkIndex(Long documentId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(DISTINCT chunk_index) FROM kb_chunk WHERE doc_id = ?", Integer.class, documentId);
    }

    private int countChunksWithIndexAtLeast(Long documentId, int index) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM kb_chunk WHERE doc_id = ? AND chunk_index >= ?",
                Integer.class, documentId, index);
    }

    private void join(Thread thread) {
        try {
            thread.join(60_000L);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待并发线程结束被中断", ex);
        }
        assertThat(thread.isAlive()).as("线程 %s 应在超时前结束", thread.getName()).isFalse();
    }
}
