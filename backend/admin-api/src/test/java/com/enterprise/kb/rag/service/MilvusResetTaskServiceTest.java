package com.enterprise.kb.rag.service;

import com.enterprise.kb.common.metrics.MetricsProperties;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.vector.config.MilvusClientProvider;
import com.enterprise.kb.vector.config.MilvusProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P6-05 任务 1.1】异步重置任务：接口立即返回、后台重建、任务状态可查。
 *
 * <p>核心契约（同步 reset 的教训）：</p>
 * <ul>
 *   <li>提交必须在毫秒级返回，<b>不</b>同步等 RPC；</li>
 *   <li>任务状态可轮询：PENDING/RUNNING → success/failed，并带探测结果与耗时；</li>
 *   <li>同一时刻只允许一个重置任务（并发 reset 只会互相踩）；</li>
 *   <li>任务仅内存保存，未知 taskId 返回空（服务重启即丢）。</li>
 * </ul>
 */
@Tag("unit")
@DisplayName("P6-05 Milvus 异步重置任务")
class MilvusResetTaskServiceTest {

    private MilvusClientProvider provider;

    private MilvusResetTaskService service;

    private SimpleMeterRegistry meterRegistry;

    private MilvusProperties properties;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        new MetricsRegistry(meterRegistry, new MetricsProperties(), null);
        provider = mock(MilvusClientProvider.class);
        properties = new MilvusProperties();
        service = new MilvusResetTaskService(provider, properties);
    }

    @Test
    @DisplayName("TC-P605-R1 提交立即返回 taskId，后台探活成功后任务状态为 success")
    void submitReturnsImmediatelyAndSucceeds() throws Exception {
        when(provider.probeForReset(anyLong())).thenReturn(true);

        Map<String, Object> submitted = service.submitAsync("单元测试");

        assertThat(submitted).containsEntry("accepted", true)
                .containsEntry("mode", "async")
                .containsKey("taskId");
        String taskId = String.valueOf(submitted.get("taskId"));

        Map<String, Object> task = awaitTask(taskId);
        assertThat(task).containsEntry("status", "success")
                .containsEntry("mode", "async")
                .containsEntry("probeOk", true);
        verify(provider).reset("单元测试");
        // 【P6-08 D17】reset 运维操作独立计数，成功路径 result=success
        awaitResetOperate("success");
    }

    @Test
    @DisplayName("TC-P605-R2 探活失败时任务状态为 failed 并写明原因，指标按 failed 计数")
    void probeFailureMarksTaskFailed() throws Exception {
        when(provider.probeForReset(anyLong())).thenReturn(false);

        Map<String, Object> submitted = service.submitAsync("Milvus 不可用");
        String taskId = String.valueOf(submitted.get("taskId"));

        Map<String, Object> task = awaitTask(taskId);
        assertThat(task).containsEntry("status", "failed")
                .containsEntry("probeOk", false);
        assertThat(String.valueOf(task.get("message"))).contains("探活失败");
        // 【P6-06 D15】失败的任务必须用独立短超时探活（默认 2s），不能再复用业务 RPC 的 3×10s
        org.mockito.InOrder inOrder = org.mockito.Mockito.inOrder(provider);
        inOrder.verify(provider).reset("Milvus 不可用");
        inOrder.verify(provider).probeForReset(2_000L);
        awaitResetOperate("fail");
    }

    @Test
    @DisplayName("TC-P606-R6 reset 任务只传短超时：即使业务侧 rpc-timeout 是 10s 也不会跑满 31s")
    void resetProbeUsesShortTimeout() throws Exception {
        properties.setRecoverProbeTimeoutMs(1_500);
        when(provider.probeForReset(anyLong())).thenReturn(true);

        Map<String, Object> submitted = service.submitAsync("短超时");
        awaitTask(String.valueOf(submitted.get("taskId")));

        verify(provider).probeForReset(1_500L);
    }

    @Test
    @DisplayName("TC-P605-R3 已有任务在执行时拒绝重复提交，避免并发 reset 互踩")
    void duplicateSubmitRejectedWhileRunning() throws Exception {
        CountDownLatch block = new CountDownLatch(1);
        when(provider.probeForReset(anyLong())).thenAnswer(invocation -> {
            block.await(5, TimeUnit.SECONDS);
            return true;
        });

        Map<String, Object> first = service.submitAsync("第一次");
        assertThat(first).containsEntry("accepted", true);

        Map<String, Object> second = service.submitAsync("第二次");
        assertThat(second).containsEntry("accepted", false);
        assertThat(String.valueOf(second.get("message"))).contains("已有重置任务");

        block.countDown();
        awaitTask(String.valueOf(first.get("taskId")));
    }

    @Test
    @DisplayName("TC-P605-R4 未知 taskId 查询返回空：任务仅内存保存，重启即丢")
    void unknownTaskReturnsEmpty() {
        assertThat(service.find("not-exists")).isEmpty();
        assertThat(service.find(null)).isEmpty();
        assertThat(service.find("  ")).isEmpty();
    }

    @Test
    @DisplayName("TC-P605-R5 最近任务按提交时间倒序，limit 生效且有上限")
    void recentTasksAreOrderedAndLimited() throws Exception {
        when(provider.probeForReset(anyLong())).thenReturn(true);
        String first = String.valueOf(service.submitAsync("A").get("taskId"));
        awaitTask(first);
        Thread.sleep(5L);
        String second = String.valueOf(service.submitAsync("B").get("taskId"));
        awaitTask(second);

        assertThat(service.recent(1)).hasSize(1);
        assertThat(service.recent(1).get(0)).containsEntry("taskId", second);
        assertThat(service.recent(999)).hasSize(2);
    }

    /**
     * 等待 reset 运维计数出现：任务状态先于计数落库，直接断言会有竞态。
     *
     * @param result success|fail
     */
    private void awaitResetOperate(String result) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3_000L;
        while (System.currentTimeMillis() < deadline) {
            if (meterRegistry.counter("app.milvus.reset_operate_total", "result", result).count() >= 1.0D) {
                return;
            }
            Thread.sleep(20L);
        }
        throw new AssertionError("reset_operate_total 未在 3s 内出现：result=" + result);
    }

    private Map<String, Object> awaitTask(String taskId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000L;
        while (System.currentTimeMillis() < deadline) {
            Map<String, Object> task = service.find(taskId).orElse(null);
            if (task != null) {
                String status = String.valueOf(task.get("status"));
                if ("success".equals(status) || "failed".equals(status)) {
                    return task;
                }
            }
            Thread.sleep(20L);
        }
        throw new AssertionError("任务在 5s 内未结束：" + taskId);
    }


}
