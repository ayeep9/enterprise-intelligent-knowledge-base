package com.enterprise.kb.parse;

import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.parser.DocumentParser;
import com.enterprise.kb.parse.mapper.KbDocumentParseTaskMapper;
import com.enterprise.kb.parse.service.ParseTaskScheduler;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import com.enterprise.kb.storage.ObjectStorageClient;
import com.enterprise.kb.storage.StorageProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P2-16】解析任务调度内核验收测试（TC-P1 / TC-P2 / TC-P4）。
 *
 * <p><b>为什么用 {@code @SpringBootTest(properties = ...)} 打开开关</b>：
 * 测试默认关闭解析任务调度（见 {@code src/test/resources/application.properties}），
 * 避免"上传即自动解析"与既有用例的状态断言产生时序竞争；本类显式打开，
 * 并把派发间隔调到 1 小时 = 关掉后台定时器，改由用例手动调用
 * {@link ParseTaskScheduler#dispatchOnce()} 驱动，保证结果确定（不依赖 sleep 抢时序）。</p>
 *
 * <p><b>为什么不用 {@code @Transactional}</b>：任务由消费线程在<b>另一条连接</b>上执行与回写，
 * 测试事务里未提交的数据它看不到（会变成"假绿"）。因此这里提交真实数据，
 * 在 {@link #cleanUp()} 中用 JdbcTemplate 物理清理任务/死信/文档/切片与对应的 Redis 键。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.parse.task.enabled=true",
        "kb.parse.task.dispatch-interval-ms=3600000",
        "kb.parse.task.max-retry=2",
        "kb.parse.task.retry-backoff-seconds=1",
        "kb.minio.bucket=kb-documents-test"
})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("P2-16：解析任务调度内核")
@org.junit.jupiter.api.Tag("integration")
class ParseTaskSchedulerTest {

    private static final long PRIVATE_KB_ID = 1L;

    /** 等待异步任务收敛的最长秒数 */
    private static final int AWAIT_SECONDS = 30;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ParseTaskScheduler scheduler;

    @Autowired
    private KbDocumentParseTaskMapper taskMapper;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private ObjectStorageClient storageClient;

    @Autowired
    private StorageProperties storageProperties;

    /** 解析器替身：用于统计"解析到底跑了几次"以及注入失败 */
    @MockitoSpyBean
    private DocumentParser documentParser;

    /** 本次测试创建的文档ID，用于逐条清理 */
    private final List<Long> createdDocumentIds = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        for (Long documentId : createdDocumentIds) {
            jdbcTemplate.update("DELETE FROM kb_document_parse_task WHERE doc_id = ?", documentId);
            jdbcTemplate.update("DELETE FROM kb_document_parse_dl WHERE doc_id = ?", documentId);
            jdbcTemplate.update("DELETE FROM kb_chunk WHERE doc_id = ?", documentId);
            jdbcTemplate.update("DELETE FROM kb_document WHERE id = ?", documentId);
            // Redis 侧同样清理：队列成员、延迟条目与任务锁
            redisTemplate.opsForList().remove("parse:task:queue", 0, String.valueOf(documentId));
            redisTemplate.opsForZSet().remove("parse:task:delayed", String.valueOf(documentId));
            redisTemplate.delete("parse:task:lock:" + documentId);
        }
        createdDocumentIds.clear();
        jdbcTemplate.update(
                "UPDATE kb_knowledge_base SET doc_count = "
                        + "(SELECT COUNT(*) FROM kb_document WHERE kb_id = ? AND deleted = 0) WHERE id = ?",
                PRIVATE_KB_ID, PRIVATE_KB_ID);
    }

    @AfterAll
    void tearDown() {
        wipeTestBucket();
    }

    // ==================================================================
    // TC-P1：上传 → 排队 → 消费 → 成功 → 文档状态同步
    // ==================================================================

    @Test
    @DisplayName("TC-P1：上传自动生成排队任务，消费后任务成功且 kb_document.status 同步为 2")
    void uploadShouldEnqueueTaskAndSucceed() throws Exception {
        String token = login("admin", "123456");
        long documentId = uploadText(token, PRIVATE_KB_ID, "P2-16排队成功.txt",
                "第一段：年假需提前三个工作日申请。\n\n第二段：病假需提供医院证明。");

        // 1) 上传成功后立刻应能看到一条「排队中」任务，且最大重试次数取自配置（本用例配成 2）
        Map<String, Object> task = taskRow(documentId);
        assertThat(task).as("上传成功后应自动生成解析任务").isNotNull();
        assertThat(task.get("task_status")).isEqualTo(0);
        assertThat(task.get("retry_count")).isEqualTo(0);
        assertThat(task.get("max_retry")).isEqualTo(2);
        assertThat(task.get("next_execute_time")).isNotNull();

        // 2) 手动派发一轮：Redis 队列 + 数据库兜底 → 消费线程执行解析
        scheduler.dispatchOnce();

        // 3) 任务收敛为成功，且耗时被记录
        Map<String, Object> finished = awaitTaskStatus(documentId, 2);
        assertThat(finished.get("retry_count")).isEqualTo(0);
        assertThat(finished.get("duration_ms")).isNotNull();
        assertThat(finished.get("finished_at")).isNotNull();

        // 4) 双写规则：任务成功 → 文档状态同步为解析成功，切片已落库
        assertThat(documentStatus(documentId)).isEqualTo(KbDocument.STATUS_SUCCESS);
        assertThat(chunkCount(documentId)).isGreaterThan(0);
    }

    // ==================================================================
    // TC-P2：解析异常 → 自动重试 → 超限进入死信
    // ==================================================================

    @Test
    @DisplayName("TC-P2：解析持续异常时自动计次重试，达到上限后任务死信并生成死信记录")
    void failureShouldRetryThenMoveToDeadLetter() throws Exception {
        doThrow(new IllegalStateException("模拟解析失败：对象存储不可用"))
                .when(documentParser).parse(any(), anyString());
        String token = login("admin", "123456");
        long documentId = uploadText(token, PRIVATE_KB_ID, "P2-16死信.txt", "内容用于触发解析失败。");

        // 第 1 次执行失败 → 任务进入「可重试失败」，重试次数 1、退避时间已设置、现场被保留
        scheduler.dispatchOnce();
        Map<String, Object> firstFailure = awaitTaskStatus(documentId, 3);
        assertThat(firstFailure.get("retry_count")).isEqualTo(1);
        assertThat(String.valueOf(firstFailure.get("error_msg"))).contains("模拟解析失败");
        assertThat(String.valueOf(firstFailure.get("error_stack"))).contains("IllegalStateException");
        assertThat(firstFailure.get("next_execute_time")).isNotNull();

        // 把退避时间拨到过去（等价于等到了下一次执行时间），再派发一轮
        jdbcTemplate.update("UPDATE kb_document_parse_task SET next_execute_time = ? WHERE doc_id = ?",
                LocalDateTime.now().minusSeconds(5), documentId);
        scheduler.dispatchOnce();

        // 第 2 次失败已达 max-retry=2 → 任务置死信(5)，死信表生成记录
        Map<String, Object> dead = awaitTaskStatus(documentId, 5);
        assertThat(dead.get("retry_count")).isEqualTo(2);
        assertThat(String.valueOf(dead.get("error_msg"))).contains("已达最大重试次数");
        assertThat(dead.get("next_execute_time")).isNull();

        Map<String, Object> deadLetter = jdbcTemplate.queryForMap(
                "SELECT task_id, retry_count, max_retry, error_msg, error_stack FROM kb_document_parse_dl WHERE doc_id = ?",
                documentId);
        assertThat(deadLetter.get("task_id")).isEqualTo(dead.get("id"));
        assertThat(deadLetter.get("retry_count")).isEqualTo(2);
        assertThat(deadLetter.get("max_retry")).isEqualTo(2);
        assertThat(String.valueOf(deadLetter.get("error_msg"))).contains("模拟解析失败");
        assertThat(String.valueOf(deadLetter.get("error_stack"))).contains("IllegalStateException");

        // 文档状态由既有恢复组件（单一写入方）回写为解析失败，不会被任务调度器重复改写
        assertThat(documentStatus(documentId)).isEqualTo(KbDocument.STATUS_FAILED);
    }

    // ==================================================================
    // TC-P4：并发抢占同一个任务，只允许一次解析
    // ==================================================================

    @Test
    @DisplayName("TC-P4：数据库原子抢占在并发下只有一个赢家")
    void atomicClaimShouldAllowOnlyOneWinner() throws Exception {
        String token = login("admin", "123456");
        long documentId = uploadText(token, PRIVATE_KB_ID, "P2-16原子抢占.txt", "并发抢占验证内容。");
        Long taskId = taskIdOf(documentId);

        int threads = 10;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch start = new CountDownLatch(1);
            AtomicInteger winners = new AtomicInteger();
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit((Callable<Integer>) () -> {
                    start.await();
                    return taskMapper.claimTask(taskId, LocalDateTime.now());
                }));
            }
            start.countDown();
            for (Future<Integer> future : futures) {
                winners.addAndGet(future.get(20, TimeUnit.SECONDS));
            }
            assertThat(winners.get())
                    .as("UPDATE ... WHERE task_status = 0 必须保证只有一个线程抢占成功")
                    .isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(taskRow(documentId).get("task_status")).isEqualTo(1);
    }

    @Test
    @DisplayName("TC-P4：多线程同时消费同一任务，解析业务只执行一次（Redis 锁 + 原子抢占双重保障）")
    void concurrentConsumeShouldParseOnlyOnce() throws Exception {
        String token = login("admin", "123456");
        long documentId = uploadText(token, PRIVATE_KB_ID, "P2-16并发消费.txt",
                "第一段内容。\n\n第二段内容。\n\n第三段内容。");

        int threads = 4;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Boolean>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return scheduler.consume(documentId);
                }));
            }
            start.countDown();
            for (Future<Boolean> future : futures) {
                future.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        Map<String, Object> task = awaitTaskStatus(documentId, 2);
        assertThat(task.get("retry_count")).isEqualTo(0);
        // 关键断言：无论多少个消费者同时抢这条任务，解析只可能跑一次
        verify(documentParser, times(1)).parse(any(), anyString());
        assertThat(documentStatus(documentId)).isEqualTo(KbDocument.STATUS_SUCCESS);
        assertThat(chunkCount(documentId)).isGreaterThan(0);
    }

    // ==================================================================
    // 测试辅助
    // ==================================================================

    /**
     * 读取任务行的关键列。
     *
     * @param documentId 文档ID
     * @return 列名 → 值；不存在时返回 null
     */
    private Map<String, Object> taskRow(long documentId) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT id, task_status, retry_count, max_retry, next_execute_time, error_msg, error_stack, "
                        + "finished_at, duration_ms FROM kb_document_parse_task WHERE doc_id = ?", documentId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * 取任务ID。
     *
     * @param documentId 文档ID
     * @return 任务ID
     */
    private Long taskIdOf(long documentId) {
        Long taskId = jdbcTemplate.queryForObject(
                "SELECT id FROM kb_document_parse_task WHERE doc_id = ?", Long.class, documentId);
        assertThat(taskId).as("上传后应存在解析任务").isNotNull();
        return taskId;
    }

    /**
     * 轮询等待任务进入指定状态。
     *
     * @param documentId 文档ID
     * @param expected   期望状态
     * @return 任务行
     * @throws InterruptedException 等待被中断
     */
    private Map<String, Object> awaitTaskStatus(long documentId, int expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + AWAIT_SECONDS * 1000L;
        Map<String, Object> task = null;
        while (System.currentTimeMillis() < deadline) {
            task = taskRow(documentId);
            if (task != null && ((Number) task.get("task_status")).intValue() == expected) {
                return task;
            }
            Thread.sleep(50L);
        }
        throw new AssertionError("等待任务状态 " + expected + " 超时，最后状态=" + task);
    }

    /**
     * 文档状态。
     *
     * @param documentId 文档ID
     * @return 状态值
     */
    private int documentStatus(long documentId) {
        Integer value = jdbcTemplate.queryForObject(
                "SELECT status FROM kb_document WHERE id = ?", Integer.class, documentId);
        return value == null ? -1 : value;
    }

    /**
     * 文档切片数。
     *
     * @param documentId 文档ID
     * @return 切片数
     */
    private int chunkCount(long documentId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM kb_chunk WHERE doc_id = ?", Integer.class, documentId);
        return count == null ? 0 : count;
    }

    /**
     * 上传文本文件并登记待清理的文档ID。
     *
     * @param token    令牌
     * @param kbId     知识库ID
     * @param fileName 文件名
     * @param content  内容
     * @return 文档ID
     * @throws Exception 请求失败
     */
    private long uploadText(String token, long kbId, String fileName, String content) throws Exception {
        String body = mockMvc.perform(multipart("/api/documents/upload/simple")
                        .file(new MockMultipartFile("file", fileName, "text/plain",
                                content.getBytes(StandardCharsets.UTF_8)))
                        .param("kbId", String.valueOf(kbId))
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long documentId = objectMapper.readTree(body).path("data").path("id").asLong();
        assertThat(documentId).isPositive();
        createdDocumentIds.add(documentId);
        return documentId;
    }

    /**
     * 登录并取令牌。
     *
     * @param username 登录名
     * @param password 密码
     * @return JWT
     * @throws Exception 请求失败
     */
    private String login(String username, String password) throws Exception {
        String body = mockMvc.perform(post("/api/auth/login")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data").path("token").asText();
    }

    /**
     * 清空测试桶。
     */
    private void wipeTestBucket() {
        try {
            // 【P2-30】通过统一抽象层清理测试对象，业务/测试侧不再直接依赖 MinIO SDK
            for (String key : storageClient.listObjectKeys(null)) {
                storageClient.delete(key);
            }
        } catch (Exception ex) {
            System.out.println("[ParseTaskSchedulerTest] 清理测试桶失败（忽略）：" + ex.getMessage());
        }
    }
}
