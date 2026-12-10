package com.enterprise.kb.infrastructure.db;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 死锁重试执行器集成测试（真实 MySQL，不 mock）。
 *
 * <p><b>为什么要真库</b>：R-22 观测到的死锁是 InnoDB 记录锁 / 插入意向锁层面的现象，
 * 用 H2 或 mock 制造出来的"死锁异常"证明不了任何东西——真正要回答的问题是
 * "这个锁环在真实 InnoDB 上会不会发生、重试能不能补偿它"。</p>
 *
 * <p><b>复现的锁环与生产完全同形</b>：生产现场（{@code SHOW ENGINE INNODB STATUS}）显示
 * 两个并发解析事务在 {@code uk_chunk_doc_index} 的 {@code supremum} 记录上
 * 一方持有 {@code lock_mode X} 间隙锁、另一方等待 {@code insert intention} 锁。
 * 成因是解析落库事务固定执行"先 {@code DELETE ... WHERE doc_id = ?} 清旧切片、
 * 再批量 {@code INSERT} 新切片"：当两个文档的 doc_id 都大于索引中已有的最大 doc_id 时，
 * 两条 DELETE 会锁住<b>同一段尾部间隙</b>，随后两条 INSERT 又都要在该间隙里拿插入意向锁，
 * 于是互相等待成环。</p>
 *
 * <p>本测试用一张与 {@code kb_chunk} 同形（同款唯一索引 {@code (doc_id, chunk_index)}）的
 * 临时探针表，用栅栏把"两个事务都先 DELETE、再同时 INSERT"的时序钉死，
 * 从而<b>确定性</b>复现该锁环，而不是靠概率去撞。</p>
 *
 * <p>探针表由测试自行创建与删除，不改动任何产品表结构。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@org.junit.jupiter.api.Tag("integration")
class DeadlockRetryIntegrationTest {

    /** 探针表：结构与 kb_chunk 的关键索引同形，测试结束即删除 */
    private static final String PROBE_TABLE = "kb_deadlock_probe";

    /** 已存在的行，用来固定"尾部间隙"的位置 */
    private static final long EXISTING_DOC_ID = 1L;

    /** 两个并发事务各自的 doc_id，都必须大于已有最大 doc_id，才能落进同一段尾部间隙 */
    private static final long CONCURRENT_DOC_ID_LEFT = 100L;
    private static final long CONCURRENT_DOC_ID_RIGHT = 200L;

    /** 每个"文档"插入的切片数：真实解析一个文档有几十个切片，也让两个事务在插入阶段必然重叠 */
    private static final int CHUNKS_PER_DOC = 30;

    @Autowired
    private DeadlockRetryExecutor deadlockRetryExecutor;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private TransactionTemplate transactionTemplate;

    /** 当前库名，用于断言死锁图里的"库.表" */
    private String schema;

    @BeforeAll
    void prepareProbeTable() {
        // 死锁检测必须开启：关掉后锁环会退化成 50 秒的锁等待超时（1205），那是另一种故障
        String deadlockDetect = jdbcTemplate.queryForObject(
                "SELECT @@innodb_deadlock_detect", String.class);
        assertThat(deadlockDetect)
                .as("MySQL 必须开启 innodb_deadlock_detect，否则无法复现死锁场景")
                .isEqualTo("1");
        schema = jdbcTemplate.queryForObject("SELECT DATABASE()", String.class);

        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS " + PROBE_TABLE + " ("
                + "id BIGINT NOT NULL AUTO_INCREMENT, "
                + "doc_id BIGINT NOT NULL, "
                + "chunk_index INT NOT NULL, "
                + "payload VARCHAR(64) NOT NULL, "
                + "PRIMARY KEY (id), "
                // 与 kb_chunk 的 uk_chunk_doc_index 同形的唯一索引，是复现锁环的关键
                + "UNIQUE KEY uk_probe_doc_index (doc_id, chunk_index)"
                + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
    }

    @AfterAll
    void dropProbeTable() {
        jdbcTemplate.execute("DROP TABLE IF EXISTS " + PROBE_TABLE);
    }

    @BeforeEach
    void resetProbeRows() {
        transactionTemplate = new TransactionTemplate(transactionManager);
        // 兜底超时：万一锁环没被检测出来，也不要让用例卡到 MySQL 默认的 50 秒锁等待
        transactionTemplate.setTimeout(20);
        jdbcTemplate.execute("TRUNCATE TABLE " + PROBE_TABLE);
        jdbcTemplate.update("INSERT INTO " + PROBE_TABLE + " (doc_id, chunk_index, payload) VALUES (?, ?, ?)",
                EXISTING_DOC_ID, 0, "existing");
    }

    @Test
    @DisplayName("真实 InnoDB 死锁复现：DELETE 尾部间隙锁 + INSERT 插入意向锁成环，重试补偿后两个事务都成功")
    void shouldCompensateRealDeadlockByRetry() {
        AtomicInteger totalDeadlocks = new AtomicInteger();
        AtomicInteger totalAttempts = new AtomicInteger();
        CyclicBarrier bothDeleted = new CyclicBarrier(2);

        // 两个线程各自走"删旧切片 → 插新切片"的落库事务，时序由栅栏钉死：
        // 双方都必须先持有尾部间隙锁，然后才同时尝试插入
        List<ParseWriteTask> tasks = List.of(
                new ParseWriteTask("left", CONCURRENT_DOC_ID_LEFT, bothDeleted, totalDeadlocks, totalAttempts),
                new ParseWriteTask("right", CONCURRENT_DOC_ID_RIGHT, bothDeleted, totalDeadlocks, totalAttempts));
        tasks.forEach(ParseWriteTask::start);
        tasks.forEach(task -> task.awaitFinish());

        assertThat(tasks)
                .as("两个并发落库事务最终都应成功（死锁牺牲者由重试补偿）")
                .allSatisfy(task -> assertThat(task.failure.get())
                        .as("线程 %s 不应失败", task.name)
                        .isNull());
        assertThat(totalDeadlocks.get())
                .as("至少有一个事务应被 InnoDB 选为死锁牺牲者（锁环真实发生）")
                .isGreaterThanOrEqualTo(1);
        assertThat(totalAttempts.get())
                .as("牺牲者必然重试一次，因此总尝试次数应大于并发事务数")
                .isGreaterThan(2);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM " + PROBE_TABLE + " WHERE doc_id IN (?, ?)",
                Integer.class, CONCURRENT_DOC_ID_LEFT, CONCURRENT_DOC_ID_RIGHT))
                .as("两个文档的整批切片都应落库，且被回滚的事务不留下半批脏数据")
                .isEqualTo(2 * CHUNKS_PER_DOC);
        assertThat(jdbcTemplate.queryForList(
                "SELECT doc_id FROM " + PROBE_TABLE + " WHERE doc_id IN (?, ?) GROUP BY doc_id HAVING COUNT(*) = ?",
                Long.class, CONCURRENT_DOC_ID_LEFT, CONCURRENT_DOC_ID_RIGHT, CHUNKS_PER_DOC))
                .as("两个文档都应各自完整落库 %s 个切片", CHUNKS_PER_DOC)
                .hasSize(2);
    }

    /**
     * 验证死锁现场可观测：InnoDB 会留存最近一次死锁的完整锁信息，执行器能把它抽成可定位的摘要。
     *
     * <p><b>前置约定</b>：断言针对 InnoDB 全局的 {@code LATEST DETECTED DEADLOCK}，
     * 因此本用例不能在"其他会制造死锁的场景并发执行"时运行（surefire 默认串行，满足该前提）。
     * 若将来改成并发跑测试，需要把断言收敛为"能读到完整死锁图"，去掉对具体表名的断言。</p>
     */
    @Test
    @DisplayName("死锁可观测：InnoDB 留存锁环现场，执行器能抽取库表/索引/牺牲事务用于定位")
    void shouldCaptureDeadlockGraphForLocalization() {
        // 用一个只尝试 1 次的执行器：本用例只关心"死锁现场是否留得下来"
        DeadlockRetryProperties single = new DeadlockRetryProperties();
        single.setMaxAttempts(1);
        DeadlockRetryExecutor noRetry = new DeadlockRetryExecutor(single, jdbcTemplate);

        CyclicBarrier bothDeleted = new CyclicBarrier(2);
        AtomicInteger deadlocks = new AtomicInteger();
        AtomicInteger attempts = new AtomicInteger();
        ParseWriteTask left = new ParseWriteTask("left", CONCURRENT_DOC_ID_LEFT, bothDeleted, deadlocks, attempts);
        ParseWriteTask right = new ParseWriteTask("right", CONCURRENT_DOC_ID_RIGHT, bothDeleted, deadlocks, attempts);
        left.executorOverride = noRetry;
        right.executorOverride = noRetry;
        left.start();
        right.start();
        left.awaitFinish();
        right.awaitFinish();

        assertThat(deadlocks.get()).as("应发生死锁").isGreaterThanOrEqualTo(1);

        String section = deadlockRetryExecutor.loadLatestDeadlockSection();
        assertThat(section)
                .as("应能从 SHOW ENGINE INNODB STATUS 读到刚才的死锁图")
                .isNotNull()
                .contains(PROBE_TABLE)
                .contains("*** (1) TRANSACTION:")
                .contains("RECORD LOCKS")
                .contains("insert intention");
        assertThat(DeadlockRetryExecutor.summarize(section))
                .as("摘要应直接指出库表、索引与牺牲事务，免去人工翻 InnoDB 输出")
                .contains("表=" + schema + "." + PROBE_TABLE)
                .contains("索引=uk_probe_doc_index")
                .contains("事务数=2");
    }

    /**
     * 一个"解析落库写事务"的等价任务：先 DELETE 再 INSERT，两者之间用栅栏与对手对齐时序。
     */
    private final class ParseWriteTask {

        private final String name;
        private final long docId;
        private final CyclicBarrier bothDeleted;
        private final AtomicInteger deadlockCounter;
        private final AtomicInteger totalAttemptCounter;

        /** 本线程自己的尝试次数：不能用共享计数器，否则某个线程会误判"我不是第一次尝试"而跳过栅栏 */
        private final AtomicInteger ownAttempts = new AtomicInteger();
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private final Thread thread;

        private DeadlockRetryExecutor executorOverride;

        ParseWriteTask(String name, long docId, CyclicBarrier bothDeleted,
                       AtomicInteger deadlockCounter, AtomicInteger totalAttemptCounter) {
            this.name = name;
            this.docId = docId;
            this.bothDeleted = bothDeleted;
            this.deadlockCounter = deadlockCounter;
            this.totalAttemptCounter = totalAttemptCounter;
            this.thread = new Thread(this::run, "parse-write-" + name);
            this.thread.setDaemon(true);
        }

        private void run() {
            DeadlockRetryExecutor executor = (executorOverride != null) ? executorOverride : deadlockRetryExecutor;
            try {
                executor.execute("集成测试：解析落库 docId=" + docId, () -> {
                    int attempt = ownAttempts.incrementAndGet();
                    totalAttemptCounter.incrementAndGet();
                    try {
                        return transactionTemplate.execute(status -> {
                            // 1) 清旧切片：本次没有匹配行，InnoDB 会对"doc_id 应落的那段间隙"加间隙锁
                            jdbcTemplate.update("DELETE FROM " + PROBE_TABLE + " WHERE doc_id = ?", docId);
                            if (attempt == 1) {
                                // 只在首次尝试对齐时序：确保双方都已持锁后再插入，锁环才是必然的
                                awaitBothDeleted();
                                // 双方都停在自己的事务里（各自持着尾部间隙锁）200ms，
                                // 保证"两条 INSERT 必然同时在飞"——否则先醒的一方可能已经提交，
                                // 锁环退化成单向等待，用例就会随调度抖动而时绿时红。
                                // 这里只是钉死时序，锁冲突本身完全由真实 InnoDB 产生。
                                holdTransactionOpenBriefly(200L);
                            }
                            // 2) 批量插入新切片（同 doc_id 的多条 chunk_index）：
                            //    每条插入都要在同一段尾部间隙里拿插入意向锁 → 与对手的间隙锁互斥成环
                            for (int chunkIndex = 0; chunkIndex < CHUNKS_PER_DOC; chunkIndex++) {
                                jdbcTemplate.update("INSERT INTO " + PROBE_TABLE
                                        + " (doc_id, chunk_index, payload) VALUES (?, ?, ?)",
                                        docId, chunkIndex, name);
                            }
                            return attempt;
                        });
                    } catch (RuntimeException ex) {
                        // 用执行器自己的判定口径统计死锁：Spring/驱动在不同包装层下抛出的
                        // 异常类型并不统一（有的是 DeadlockLoserDataAccessException，
                        // 有的只剩错误信息），按类型判定会漏计
                        if (DeadlockRetryExecutor.isDeadlock(ex)) {
                            deadlockCounter.incrementAndGet();
                        }
                        throw ex;
                    }
                });
            } catch (Throwable ex) {
                failure.set(ex);
            }
        }

        private void start() {
            thread.start();
        }

        private void awaitBothDeleted() {
            // 栅栏会抛受检异常，而事务回调不允许受检异常，这里统一转成运行时异常
            try {
                bothDeleted.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("等待并发时序对齐被中断", ex);
            } catch (BrokenBarrierException | TimeoutException ex) {
                throw new IllegalStateException("等待并发时序对齐失败，锁环无法确定性复现", ex);
            }
        }

        private void holdTransactionOpenBriefly(long millis) {            try {
                Thread.sleep(millis);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("事务内等待被中断", ex);
            }
        }

        private void awaitFinish() {
            try {
                thread.join(TimeUnit.SECONDS.toMillis(30));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("等待线程结束被中断：" + name, ex);
            }
        }
    }
}
