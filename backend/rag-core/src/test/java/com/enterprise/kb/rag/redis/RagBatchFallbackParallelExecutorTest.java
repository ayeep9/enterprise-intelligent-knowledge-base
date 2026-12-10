package com.enterprise.kb.rag.redis;

import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-27】并发兜底执行器：正常并发、关闭回退串行、拒绝回退、超时捕获、线程池重建。
 *
 * <p>这里断言的是"语义不变量"而不是线程数细节：</p>
 * <ul>
 *   <li>关闭时与 P3-26 完全一致（{@code parallel=false}、顺序执行）；</li>
 *   <li>开启时结果顺序、条数、成功计数与串行完全等价；</li>
 *   <li>池满/信号量不足时任务<b>一条都不能丢</b>，只是退回串行；</li>
 *   <li>超时只影响该条任务，不影响其余任务与调用方。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class RagBatchFallbackParallelExecutorTest {

    private static ValidatorFactory factory;

    private final List<RagBatchFallbackParallelExecutorService> created = new ArrayList<>();

    @BeforeAll
    static void setUpClass() {
        factory = Validation.buildDefaultValidatorFactory();
    }

    @AfterAll
    static void tearDownClass() {
        factory.close();
    }

    @AfterEach
    void tearDown() {
        created.forEach(RagBatchFallbackParallelExecutorService::destroy);
        created.clear();
    }

    private RagBatchFallbackParallelService configService(boolean enable, int core, int max, int queue, int permits) {
        RagBatchFallbackParallelService service = new RagBatchFallbackParallelService(new MockEnvironment(),
                new RagBatchFallbackParallelValidator(factory.getValidator()));
        RagBatchFallbackParallelProperties properties = new RagBatchFallbackParallelProperties();
        properties.setEnable(enable);
        properties.setCorePoolSize(core);
        properties.setMaxPoolSize(max);
        properties.setQueueCapacity(queue);
        properties.setPermitMaxConcurrent(permits);
        properties.setAwaitTerminationSeconds(5);
        properties.setWrapTaskTimeout(true);
        assertThat(service.reload(properties, "test-setup")).isTrue();
        return service;
    }

    private RagBatchFallbackParallelExecutorService executor(RagBatchFallbackParallelService service) {
        RagBatchFallbackParallelExecutorService executor = new RagBatchFallbackParallelExecutorService(service);
        created.add(executor);
        return executor;
    }

    private RagBatchFallbackParallelExecutorService.FallbackTask<Integer> task(String id, long sleepMs,
                                                                               List<String> threads) {
        return new RagBatchFallbackParallelExecutorService.FallbackTask<>(id, "key-" + id, () -> {
            threads.add(Thread.currentThread().getName());
            if (sleepMs > 0) {
                try {
                    Thread.sleep(sleepMs);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
            }
            return 1;
        });
    }

    @Test
    @DisplayName("TC-BE1 开关关闭：串行执行，parallel=false（等价 P3-26）")
    void disabledRunsSequentially() {
        RagBatchFallbackParallelExecutorService executor = executor(configService(false, 4, 16, 256, 8));
        List<String> threads = new CopyOnWriteArrayList<>();
        List<RagBatchFallbackParallelExecutorService.FallbackTask<Integer>> tasks = List.of(
                task("t0", 20, threads), task("t1", 20, threads), task("t2", 20, threads));

        RagBatchFallbackParallelExecutorService.BatchResult<Integer> result =
                executor.execute("read", "unit", tasks, 0L);

        assertThat(result.parallel()).isFalse();
        assertThat(result.rejected()).isFalse();
        assertThat(result.items()).hasSize(3);
        assertThat(result.successCount()).isEqualTo(3);
        assertThat(result.items()).allMatch(RagBatchFallbackParallelExecutorService.ItemResult::ok);
        assertThat(result.items()).extracting(RagBatchFallbackParallelExecutorService.ItemResult::id)
                .containsExactly("t0", "t1", "t2");
        // 串行：三条任务都在调用线程上执行
        assertThat(threads).allMatch(name -> !name.startsWith(RagBatchFallbackParallelExecutorService.THREAD_PREFIX));
    }

    @Test
    @DisplayName("TC-BE2 开关开启：并发执行且结果顺序与输入一致")
    void enabledRunsConcurrently() {
        RagBatchFallbackParallelExecutorService executor = executor(configService(true, 4, 16, 256, 8));
        List<String> threads = new CopyOnWriteArrayList<>();
        List<RagBatchFallbackParallelExecutorService.FallbackTask<Integer>> tasks = List.of(
                task("t0", 150, threads), task("t1", 150, threads),
                task("t2", 150, threads), task("t3", 150, threads));

        long startAt = System.nanoTime();
        RagBatchFallbackParallelExecutorService.BatchResult<Integer> result =
                executor.execute("read", "unit", tasks, 0L);
        long costMs = (System.nanoTime() - startAt) / 1_000_000L;

        assertThat(result.parallel()).isTrue();
        assertThat(result.successCount()).isEqualTo(4);
        assertThat(result.items()).extracting(RagBatchFallbackParallelExecutorService.ItemResult::id)
                .containsExactly("t0", "t1", "t2", "t3");
        assertThat(threads).anyMatch(name -> name.startsWith(RagBatchFallbackParallelExecutorService.THREAD_PREFIX));
        // 串行需要 600ms 以上，并发应显著更快（留足 CI 抖动余量）
        assertThat(costMs).isLessThan(500L);
        assertThat(executor.snapshot()).containsEntry("initialized", true)
                .containsEntry("totalSuccess", 4L);
    }

    @Test
    @DisplayName("TC-BE3 许可被占满：不等死，自动回退串行且任务一条不丢")
    void semaphoreExhaustedFallsBackToSequential() throws InterruptedException {
        // 许可只有 2 个：占用线程先把许可吃满 600ms，主线程最多等 200ms 就会放弃并退回串行
        RagBatchFallbackParallelExecutorService executor = executor(configService(true, 4, 16, 256, 2));
        List<String> holderThreads = new CopyOnWriteArrayList<>();
        Thread holder = new Thread(() -> executor.execute("read", "holder", List.of(
                task("h0", 600, holderThreads), task("h1", 600, holderThreads)), 0L));
        holder.start();
        // 等到许可全部被占走（最多 2s）
        long waitDeadline = System.currentTimeMillis() + 2_000L;
        while (executor.permitsAvailable() > 0 && System.currentTimeMillis() < waitDeadline) {
            Thread.sleep(10L);
        }
        assertThat(executor.permitsAvailable()).isZero();

        List<String> threads = new CopyOnWriteArrayList<>();
        RagBatchFallbackParallelExecutorService.BatchResult<Integer> result =
                executor.execute("write", "unit", List.of(
                        task("t0", 10, threads), task("t1", 10, threads), task("t2", 10, threads)), 0L);

        assertThat(result.items()).hasSize(3);
        assertThat(result.successCount()).isEqualTo(3);
        assertThat(result.rejected()).isTrue();
        assertThat(executor.snapshot()).containsEntry("lastSequentialReason",
                RagBatchFallbackParallelExecutorService.SEQUENTIAL_SEMAPHORE);
        assertThat((Long) executor.snapshot().get("sequentialFallbacks")).isGreaterThanOrEqualTo(1L);
        holder.join(TimeUnit.SECONDS.toMillis(5));
    }

    @Test
    @DisplayName("TC-BE4 单条超时：仅该条标记超时，其余照常成功")
    void taskTimeoutCaptured() {
        RagBatchFallbackParallelExecutorService executor = executor(configService(true, 4, 16, 256, 8));
        List<String> threads = new CopyOnWriteArrayList<>();
        List<RagBatchFallbackParallelExecutorService.FallbackTask<Integer>> tasks = List.of(
                task("fast", 10, threads), task("slow", 900, threads));

        RagBatchFallbackParallelExecutorService.BatchResult<Integer> result =
                executor.execute("read", "unit", tasks, 120L);

        assertThat(result.items()).hasSize(2);
        assertThat(result.items().get(0).ok()).isTrue();
        assertThat(result.items().get(1).ok()).isFalse();
        assertThat(result.items().get(1).timedOut()).isTrue();
        assertThat(result.successCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("TC-BE5 关闭超时包装时，慢任务只要不超批次等待就成功")
    void wrapDisabledUsesBatchDeadlineOnly() {
        RagBatchFallbackParallelService service = configService(true, 4, 16, 256, 8);
        RagBatchFallbackParallelProperties properties = new RagBatchFallbackParallelProperties();
        properties.setEnable(true);
        properties.setCorePoolSize(4);
        properties.setMaxPoolSize(16);
        properties.setQueueCapacity(256);
        properties.setPermitMaxConcurrent(8);
        properties.setAwaitTerminationSeconds(5);
        properties.setWrapTaskTimeout(false);
        assertThat(service.reload(properties, "no-wrap")).isTrue();

        RagBatchFallbackParallelExecutorService executor = executor(service);
        List<String> threads = new CopyOnWriteArrayList<>();
        List<RagBatchFallbackParallelExecutorService.FallbackTask<Integer>> tasks = List.of(
                task("slow", 250, threads));

        RagBatchFallbackParallelExecutorService.BatchResult<Integer> result =
                executor.execute("read", "unit", tasks, 50L);

        assertThat(result.items().get(0).ok()).isTrue();
        assertThat(result.items().get(0).timedOut()).isFalse();
    }

    @Test
    @DisplayName("TC-BE6 任务内异常被捕获，不向调用方抛出")
    void taskExceptionCaptured() {
        RagBatchFallbackParallelExecutorService executor = executor(configService(true, 2, 8, 64, 4));
        RagBatchFallbackParallelExecutorService.FallbackTask<Integer> boom =
                new RagBatchFallbackParallelExecutorService.FallbackTask<>("boom", "key-boom", () -> {
                    throw new IllegalStateException("redis down");
                });

        RagBatchFallbackParallelExecutorService.BatchResult<Integer> result =
                executor.execute("read", "unit", List.of(boom), 0L);

        assertThat(result.items()).hasSize(1);
        assertThat(result.items().get(0).ok()).isFalse();
        assertThat(result.items().get(0).error()).isInstanceOf(IllegalStateException.class);
        assertThat(result.successCount()).isZero();
        assertThat(executor.snapshot().get("totalFail")).isEqualTo(1L);
    }

    @Test
    @DisplayName("TC-BE7 配置热刷新后线程池重建，旧池进入关闭且计数 +1")
    void poolRebuiltOnConfigChange() {
        RagBatchFallbackParallelService service = configService(true, 2, 4, 32, 2);
        RagBatchFallbackParallelExecutorService executor = executor(service);
        List<String> threads = new CopyOnWriteArrayList<>();
        executor.execute("read", "warmup", List.of(task("w0", 0, threads)), 0L);
        String before = String.valueOf(executor.snapshot().get("poolFingerprint"));

        RagBatchFallbackParallelProperties bigger = new RagBatchFallbackParallelProperties();
        bigger.setEnable(true);
        bigger.setCorePoolSize(6);
        bigger.setMaxPoolSize(12);
        bigger.setQueueCapacity(128);
        bigger.setPermitMaxConcurrent(6);
        bigger.setAwaitTerminationSeconds(5);
        bigger.setWrapTaskTimeout(true);
        assertThat(service.reload(bigger, "grow")).isTrue();
        executor.refreshPoolIfNeeded("unit");

        assertThat(String.valueOf(executor.snapshot().get("poolFingerprint"))).isNotEqualTo(before);
        assertThat(executor.snapshot().get("rebuildCount")).isEqualTo(1L);
        assertThat(executor.activeThreads()).isGreaterThanOrEqualTo(0);
    }

    @Test
    @DisplayName("TC-BE8 人工重建 + 统计重置 + 空批次边界")
    void resetAndEmptyBatch() {
        RagBatchFallbackParallelService service = configService(true, 2, 4, 32, 2);
        RagBatchFallbackParallelExecutorService executor = executor(service);
        List<String> threads = new CopyOnWriteArrayList<>();
        executor.execute("read", "warmup", List.of(task("w0", 0, threads), task("w1", 0, threads)), 0L);

        RagBatchFallbackParallelExecutorService.BatchResult<Integer> empty =
                executor.execute("read", "empty", List.of(), 0L);
        assertThat(empty.items()).isEmpty();
        assertThat(empty.parallel()).isFalse();

        long before = executor.resetStatistics();
        assertThat(before).isEqualTo(2L);
        assertThat(executor.snapshot()).containsEntry("totalRequests", 0L).containsEntry("totalSuccess", 0L);
        executor.resetPool("unit-reset");
        assertThat(executor.snapshot().get("rebuildCount")).isEqualTo(1L);
    }

    @Test
    @DisplayName("TC-BE9 并发上限：许可数小于任务数时按许可分批，全部执行完成")
    void permitsLimitConcurrency() throws InterruptedException {
        RagBatchFallbackParallelExecutorService executor = executor(configService(true, 8, 16, 256, 2));
        CountDownLatch latch = new CountDownLatch(6);
        List<Long> starts = new CopyOnWriteArrayList<>();
        List<RagBatchFallbackParallelExecutorService.FallbackTask<Integer>> tasks = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            tasks.add(new RagBatchFallbackParallelExecutorService.FallbackTask<>("p" + i, "key-p" + i, () -> {
                starts.add(System.nanoTime());
                latch.countDown();
                return 1;
            }));
        }

        RagBatchFallbackParallelExecutorService.BatchResult<Integer> result =
                executor.execute("read", "permits", tasks, 0L);

        assertThat(latch.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(result.successCount()).isEqualTo(6);
        assertThat(executor.snapshot().get("permitsAvailable")).isEqualTo(2);
    }
}
