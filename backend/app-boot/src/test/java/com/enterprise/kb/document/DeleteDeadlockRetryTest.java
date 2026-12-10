package com.enterprise.kb.document;

import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.document.service.DocumentParsePersistence;
import com.enterprise.kb.infrastructure.db.DeadlockRetryExecutor;
import com.enterprise.kb.infrastructure.db.DeadlockRetryProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.atMost;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * P1-②「删除链路死锁重试增强」验收测试。
 *
 * <p><b>缺陷</b>：删除事务内的加锁顺序是「文档 → 切片 → 知识库」，解析落库是「切片 → 文档」，
 * 两者并发构成 AB-BA 锁环；InnoDB 会挑一个事务作为牺牲者回滚（1213）。解析侧早已有
 * {@link DeadlockRetryExecutor} 兜底，删除侧此前没有，于是死锁的失败方几乎总是用户的删除请求。</p>
 *
 * <p><b>修复后的结构</b>：删除入口 {@code DocumentDeletionService} 在<b>事务外层</b>用
 * {@link DeadlockRetryExecutor} 包裹事务方法 {@code DocumentService#deleteDocumentInTransaction}，
 * 每次重试都会开启全新事务；加锁顺序保持「文档 → 切片」不变。</p>
 *
 * <p><b>覆盖内容</b></p>
 * <ul>
 *     <li>A1 删除链路确实经过既有重试器（复用而非另写一套）；</li>
 *     <li>A2/A3 瞬时死锁被吸收：删除成功、切片清 0、{@code doc_count} 恰好减 1，
 *         且耗时不少于配置的初始退避（证明指数退避被真正执行）；</li>
 *     <li>A5 非死锁异常立即失败、只调用一次、事务完整回滚；</li>
 *     <li>A4/A6 持续死锁时按上限重试后放弃，文档/切片/计数全部不变（事务原子性）；</li>
 *     <li>A7 观测埋点：死锁触发次数、重试次数、重试成功/放弃次数按增量正确累加；</li>
 *     <li>A8 真实并发死锁：一个连接按「切片 → 文档」顺序持锁，与真实删除请求形成锁环，
 *         删除请求必须最终成功（牺牲者由重试补偿）。</li>
 * </ul>
 *
 * <p><b>测试技巧</b>：用 {@code @MockitoSpyBean} 替换重试器与切片持久化组件来注入/观测故障，
 * 与修复方案的内部结构（字段名、类名）解耦；本类不开测试事务（并发用例需要真实提交），
 * 因此用 {@link #cleanup()} 在用例结束后清理数据。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest
@AutoConfigureMockMvc
@DisplayName("P1-②：删除链路死锁重试增强（指数退避 + 观测埋点 + 事务原子性）")
@org.junit.jupiter.api.Tag("integration")
class DeleteDeadlockRetryTest {

    /** 并发用例最多尝试的轮数：真实死锁由 InnoDB 判定，允许个别轮次因调度未成环 */
    private static final int CONCURRENT_ROUNDS = 3;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private KbDocumentMapper documentMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private DeadlockRetryProperties retryProperties;

    /** 故障注入点：切片删除（删除链路中与解析链路竞争的行锁所在） */
    @MockitoSpyBean
    private DocumentParsePersistence parsePersistence;

    /** 观测点：删除链路是否真的经过既有重试器 + 埋点计数 */
    @MockitoSpyBean
    private DeadlockRetryExecutor deadlockRetry;

    /** 用例内创建的知识库，结束后清理（本类不开测试事务） */
    private final List<Long> createdKbIds = new ArrayList<>();

    private String adminToken;

    @AfterEach
    void cleanup() {
        if (adminToken == null) {
            return;
        }
        for (Long kbId : createdKbIds) {
            try {
                mockMvc.perform(delete("/api/knowledge-bases/" + kbId)
                        .header("Authorization", "Bearer " + adminToken));
            } catch (Exception ignored) {
                // 清理失败不影响用例结论
            }
        }
        createdKbIds.clear();
    }

    // ==================================================================
    // A1：删除链路必须接入既有重试器
    // ==================================================================

    @Test
    @DisplayName("A1：删除文档的写操作必须经过 DeadlockRetryExecutor（复用既有重试能力）")
    void deletePathShouldGoThroughDeadlockRetryExecutor() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, "P1死锁-A1");
        long documentId = uploadSimple(token, kbId, "deadlock-a1.txt", "A1".getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(delete("/api/documents/" + documentId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        verify(deadlockRetry, atLeastOnce()).execute(anyString(), any());
        assertThat(documentMapper.selectById(documentId)).as("文档应已逻辑删除").isNull();
    }

    // ==================================================================
    // A2 + A3 + A7：瞬时死锁被吸收 + 指数退避生效 + 埋点累加
    // ==================================================================

    @Test
    @DisplayName("A2+A3+A7：切片删除首次抛死锁时被重试吸收；退避生效、计数恰好减 1、埋点累加")
    void deleteShouldRetryAndSucceedAfterTransientDeadlock() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, "P1死锁-A2");
        long documentId = uploadSimple(token, kbId, "deadlock-a2.txt", "A2".getBytes(StandardCharsets.UTF_8));
        int docCountBefore = docCount(kbId);
        DeadlockRetryExecutor.RetryMetrics metricsBefore = deadlockRetry.metrics();

        // 第一次调用抛死锁（含 1213，DeadlockRetryExecutor.isDeadlock 认可该信号），其余走真实实现
        doThrow(deadlock()).doCallRealMethod().when(parsePersistence).deleteChunksByDocument(anyLong());

        long startedAt = System.currentTimeMillis();
        mockMvc.perform(delete("/api/documents/" + documentId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
        long elapsed = System.currentTimeMillis() - startedAt;

        verify(parsePersistence, times(2)).deleteChunksByDocument(documentId);
        assertThat(documentMapper.selectById(documentId)).as("重试后文档应被删除").isNull();
        assertThat(chunkCount(documentId)).as("切片应被清理").isZero();
        assertThat(docCount(kbId)).as("doc_count 恰好减 1（重试不得重复扣减）").isEqualTo(docCountBefore - 1);

        // 指数退避：首次重试前必须等待配置的初始间隔
        assertThat(elapsed)
                .as("删除请求应至少等待一次初始退避（%s ms）", retryProperties.getInitialBackoffMs())
                .isGreaterThanOrEqualTo(retryProperties.getInitialBackoffMs());

        DeadlockRetryExecutor.RetryMetrics after = deadlockRetry.metrics();
        assertThat(after.deadlockDetected() - metricsBefore.deadlockDetected())
                .as("死锁触发次数应 +1").isEqualTo(1);
        assertThat(after.retries() - metricsBefore.retries())
                .as("实际重试次数应 +1").isEqualTo(1);
        assertThat(after.succeeded() - metricsBefore.succeeded())
                .as("重试成功次数应 +1").isEqualTo(1);
    }

    // ==================================================================
    // A5：非死锁异常不得重试（避免放大故障）
    // ==================================================================

    @Test
    @DisplayName("A5：非死锁异常必须立即失败并整体回滚，不得触发重试")
    void deleteShouldNotAmplifyNonDeadlockFailure() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, "P1死锁-A5");
        long documentId = uploadSimple(token, kbId, "deadlock-a5.txt", "A5".getBytes(StandardCharsets.UTF_8));
        int docCountBefore = docCount(kbId);
        DeadlockRetryExecutor.RetryMetrics metricsBefore = deadlockRetry.metrics();

        // 模拟"对象存储抖动"这类非死锁故障：必须原样失败，不能重试放大
        doThrow(new IllegalStateException("模拟非死锁故障：对象存储不可用"))
                .when(parsePersistence).deleteChunksByDocument(anyLong());

        mockMvc.perform(delete("/api/documents/" + documentId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(org.hamcrest.Matchers.not(0)));

        // 删除链路确实经过了重试器（A1 的契约），但真实删除方法只被调用一次
        verify(deadlockRetry, atLeastOnce()).execute(anyString(), any());
        verify(parsePersistence, times(1)).deleteChunksByDocument(documentId);
        assertThat(documentMapper.selectById(documentId)).as("失败后文档必须仍在（原子性）").isNotNull();
        assertThat(docCount(kbId)).as("失败后计数不得变化").isEqualTo(docCountBefore);

        DeadlockRetryExecutor.RetryMetrics after = deadlockRetry.metrics();
        assertThat(after.deadlockDetected() - metricsBefore.deadlockDetected())
                .as("非死锁异常不得计入死锁埋点").isZero();
        assertThat(after.retries() - metricsBefore.retries())
                .as("非死锁异常不得触发重试").isZero();
    }

    // ==================================================================
    // A4 + A6 + A7：重试耗尽后的行为与一致性
    // ==================================================================

    @Test
    @DisplayName("A4+A6+A7：持续死锁时按上限重试后放弃，文档/切片/计数全部保持不变，放弃计数 +1")
    void deleteShouldKeepDataConsistentWhenRetriesExhausted() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, "P1死锁-A4");
        long documentId = uploadSimple(token, kbId, "deadlock-a4.txt", "A4".getBytes(StandardCharsets.UTF_8));
        int docCountBefore = docCount(kbId);
        int chunkCountBefore = chunkCount(documentId);
        DeadlockRetryExecutor.RetryMetrics metricsBefore = deadlockRetry.metrics();

        // 始终死锁：重试必然耗尽
        doThrow(deadlock()).when(parsePersistence).deleteChunksByDocument(anyLong());

        mockMvc.perform(delete("/api/documents/" + documentId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(org.hamcrest.Matchers.not(0)));

        // 调用次数受 kb.db.deadlock-retry.max-attempts（默认 3）约束：既不能 1 次就放弃，也不能无限重试
        int maxAttempts = Math.max(1, retryProperties.getMaxAttempts());
        verify(parsePersistence, atLeast(2)).deleteChunksByDocument(documentId);
        verify(parsePersistence, atMost(maxAttempts)).deleteChunksByDocument(documentId);

        assertThat(documentMapper.selectById(documentId)).as("放弃后文档必须仍在").isNotNull();
        assertThat(chunkCount(documentId)).as("放弃后切片数量不得变化").isEqualTo(chunkCountBefore);
        assertThat(docCount(kbId)).as("放弃后计数不得变化").isEqualTo(docCountBefore);

        DeadlockRetryExecutor.RetryMetrics after = deadlockRetry.metrics();
        assertThat(after.gaveUp() - metricsBefore.gaveUp())
                .as("重试耗尽应计入放弃计数 +1").isEqualTo(1);
        assertThat(after.deadlockDetected() - metricsBefore.deadlockDetected())
                .as("每次尝试各计一次死锁（上限 %s 次）", maxAttempts)
                .isEqualTo(maxAttempts);
    }

    // ==================================================================
    // A8：真实并发死锁（删除 vs 解析落库的 AB-BA 锁环）
    // ==================================================================

    @Test
    @DisplayName("A8：并发删除与解析落库形成真实 AB-BA 死锁时，删除请求必须最终成功（重试吸收牺牲者）")
    void concurrentDeleteAndParseShouldNotSurfaceDeadlock() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, "P1死锁-A8");

        boolean deadlockObserved = false;
        for (int round = 1; round <= CONCURRENT_ROUNDS && !deadlockObserved; round++) {
            long documentId = uploadSimple(token, kbId, "concurrent-" + round + ".txt",
                    "并发死锁场景".getBytes(StandardCharsets.UTF_8));
            // 先解析出切片：解析侧要"先锁切片"，没有切片就构不成锁环
            mockMvc.perform(post("/api/documents/" + documentId + "/parse")
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0));
            awaitStatus(documentId, KbDocument.STATUS_SUCCESS);
            int docCountBefore = docCount(kbId);
            DeadlockRetryExecutor.RetryMetrics metricsBefore = deadlockRetry.metrics();

            deadlockObserved = runOneDeadlockRound(documentId, kbId, docCountBefore, metricsBefore, token);
        }

        assertThat(deadlockObserved)
                .as("并发删除与解析落库应能形成真实 AB-BA 死锁（%s 轮内至少 1 次）", CONCURRENT_ROUNDS)
                .isTrue();
        assertThat(deadlockRetry.metrics().toString()).as("埋点快照").isNotBlank();
    }

    /**
     * 单轮并发死锁：一个连接按「锁切片 → 要文档」的顺序持锁（等价解析落库的加锁顺序），
     * 与真实删除请求（「锁文档 → 要切片」）形成锁环。
     *
     * @param documentId    文档ID
     * @param kbId          知识库ID
     * @param docCountBefore 删除前的计数
     * @param metricsBefore 删除前的埋点快照
     * @param token         令牌
     * @return true 表示本轮观察到了真实死锁
     * @throws Exception 执行失败
     */
    private boolean runOneDeadlockRound(long documentId, long kbId, int docCountBefore,
                                        DeadlockRetryExecutor.RetryMetrics metricsBefore, String token) throws Exception {
        CountDownLatch chunkLocked = new CountDownLatch(1);
        CountDownLatch mayRequestDocLock = new CountDownLatch(1);
        AtomicReference<Throwable> holderFailure = new AtomicReference<>();
        AtomicReference<Boolean> holderDeadlock = new AtomicReference<>(false);

        Thread holder = new Thread(() -> {
            try (Connection connection = dataSource.getConnection()) {
                connection.setAutoCommit(false);
                try (Statement statement = connection.createStatement()) {
                    // ① 先锁切片（解析落库的第一步）
                    statement.executeUpdate("DELETE FROM kb_chunk WHERE doc_id = " + documentId);
                }
                chunkLocked.countDown();
                mayRequestDocLock.await(10, TimeUnit.SECONDS);
                try (Statement statement = connection.createStatement()) {
                    // ② 再要文档行锁：此时删除事务已持有文档锁并在等切片 → 成环
                    statement.execute("SELECT id FROM kb_document WHERE id = " + documentId + " FOR UPDATE");
                }
                connection.commit();
            } catch (Exception ex) {
                holderFailure.set(ex);
                holderDeadlock.set(isDeadlock(ex));
            }
        }, "deadlock-holder");
        holder.start();
        assertThat(chunkLocked.await(10, TimeUnit.SECONDS)).as("持锁线程应先拿到切片锁").isTrue();

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<String> deleteFuture = pool.submit(() -> {
                try {
                    return mockMvc.perform(delete("/api/documents/" + documentId)
                                    .header("Authorization", "Bearer " + token))
                            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
                } catch (Exception ex) {
                    throw new IllegalStateException(ex);
                }
            });
            // 等删除事务真正进入锁等待（拿不到 PROCESS 权限时退化为固定等待）
            awaitLockWait();
            mayRequestDocLock.countDown();

            String body = deleteFuture.get(20, TimeUnit.SECONDS);
            holder.join(10_000);

            assertThat(objectMapper.readTree(body).path("code").asInt())
                    .as("并发死锁下删除请求必须成功（牺牲者由重试补偿），响应=%s", body)
                    .isZero();
            assertThat(documentMapper.selectById(documentId)).as("文档应已删除").isNull();
            assertThat(chunkCount(documentId)).as("切片应被清理").isZero();
            assertThat(docCount(kbId)).as("doc_count 恰好减 1").isEqualTo(docCountBefore - 1);
            assertThat(deadlockRetry.metrics().gaveUp() - metricsBefore.gaveUp())
                    .as("并发死锁不得导致重试耗尽").isZero();

            boolean deletedSideRetried = deadlockRetry.metrics().deadlockDetected() > metricsBefore.deadlockDetected();
            boolean observed = deletedSideRetried || Boolean.TRUE.equals(holderDeadlock.get());
            assertThat(holderFailure.get())
                    .as("持锁线程若被选为牺牲者，失败原因应是死锁；否则应为空")
                    .satisfiesAnyOf(failure -> assertThat(failure).isNull(),
                            failure -> assertThat(isDeadlock((Throwable) failure)).isTrue());
            return observed;
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 等待删除事务进入 InnoDB 锁等待。
     *
     * <p>优先用 {@code information_schema.innodb_trx} 精确判断；无 PROCESS 权限或查询异常时
     * 退化为固定等待（用例仍可运行，只是对齐精度略低）。</p>
     *
     * @throws InterruptedException 等待被中断
     */
    private void awaitLockWait() throws InterruptedException {
        boolean privileged = true;
        for (int i = 0; i < 40; i++) {
            Thread.sleep(50);
            if (!privileged) {
                return;
            }
            try {
                Integer waiting = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM information_schema.innodb_trx WHERE trx_state = 'LOCK WAIT'",
                        Integer.class);
                if (waiting != null && waiting > 0) {
                    return;
                }
            } catch (Exception ex) {
                // 缺少 PROCESS 权限：退化为固定等待，避免用例因此失败
                privileged = false;
                Thread.sleep(500);
            }
        }
    }

    /**
     * 判断异常链上是否是 InnoDB 死锁（复用执行器的判定口径，避免测试自造一套）。
     *
     * @param ex 异常
     * @return 是否死锁
     */
    private boolean isDeadlock(Throwable ex) {
        return DeadlockRetryExecutor.isDeadlock(ex);
    }

    // ==================================================================
    // 测试辅助
    // ==================================================================

    /**
     * 构造可被 {@link DeadlockRetryExecutor#isDeadlock(Throwable)} 识别的死锁异常。
     *
     * @return 死锁异常
     */
    private DeadlockLoserDataAccessException deadlock() {
        return new DeadlockLoserDataAccessException("模拟 InnoDB 死锁",
                new SQLException("Deadlock found when trying to get lock; try restarting transaction", "40001", 1213));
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
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String token = objectMapper.readTree(body).path("data").path("token").asText();
        assertThat(token).as("登录未取到令牌，响应=%s", body).isNotBlank();
        adminToken = token;
        return token;
    }

    /**
     * 创建知识库并返回 ID（名称带纳秒后缀，避免重名冲突）。
     *
     * @param token  令牌
     * @param prefix 名称前缀
     * @return 知识库ID
     * @throws Exception 请求失败
     */
    private long createKnowledgeBase(String token, String prefix) throws Exception {
        String body = mockMvc.perform(post("/api/knowledge-bases")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + prefix + "-" + System.nanoTime()
                                + "\",\"description\":\"P1验收\",\"visibility\":0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long kbId = objectMapper.readTree(body).path("data").path("id").asLong();
        createdKbIds.add(kbId);
        return kbId;
    }

    /**
     * 直传文档并返回文档ID。
     *
     * @param token 令牌
     * @param kbId  知识库ID
     * @param name  文件名
     * @param bytes 内容
     * @return 文档ID
     * @throws Exception 请求失败
     */
    private long uploadSimple(String token, long kbId, String name, byte[] bytes) throws Exception {
        String body = mockMvc.perform(multipart("/api/documents/upload/simple")
                        .file(new MockMultipartFile("file", name, "text/plain", bytes))
                        .param("kbId", String.valueOf(kbId))
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data").path("id").asLong();
    }

    /**
     * 等待文档进入指定状态。
     *
     * @param documentId 文档ID
     * @param expected   期望状态
     * @throws InterruptedException 等待被中断
     */
    private void awaitStatus(long documentId, int expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 20_000L;
        while (System.currentTimeMillis() < deadline) {
            KbDocument document = documentMapper.selectById(documentId);
            if (document != null && document.getStatus() != null && document.getStatus() == expected) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("等待文档状态超时：期望 " + expected);
    }

    /**
     * 读取知识库文档计数。
     *
     * @param kbId 知识库ID
     * @return doc_count
     */
    /**
     * 【P2-07】文档计数改为"Redis 累加 + 定时差值落库"后，断言数据库值前先同步一轮，
     * 保证校验的是最终一致后的结果（重试不得重复扣减的语义不变）。
     */
    @org.springframework.beans.factory.annotation.Autowired
    private com.enterprise.kb.knowledgebase.service.DocCountSyncService docCountSyncService;

    private int docCount(long kbId) {
        docCountSyncService.syncOnce();
        Integer count = jdbcTemplate.queryForObject(
                "SELECT doc_count FROM kb_knowledge_base WHERE id = ?", Integer.class, kbId);
        return count == null ? 0 : count;
    }

    /**
     * 统计某文档的切片数量（切片为物理删除，直接用 SQL 计数最可靠）。
     *
     * @param documentId 文档ID
     * @return 切片数量
     */
    private int chunkCount(long documentId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM kb_chunk WHERE doc_id = ?", Integer.class, documentId);
        return count == null ? 0 : count;
    }
}
