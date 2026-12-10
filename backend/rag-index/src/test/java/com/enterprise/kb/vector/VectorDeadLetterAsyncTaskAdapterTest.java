package com.enterprise.kb.vector;

import com.enterprise.kb.async.constant.AsyncTaskResourceType;
import com.enterprise.kb.async.constant.AsyncTaskType;
import com.enterprise.kb.async.service.AsyncTaskService;
import com.enterprise.kb.vector.config.VectorDeadLetterAsyncProperties;
import com.enterprise.kb.vector.dto.VectorDeadLetterBatchTask;
import com.enterprise.kb.vector.entity.VectorDeleteDeadLetter;
import com.enterprise.kb.vector.mapper.VectorDeleteDeadLetterMapper;
import com.enterprise.kb.vector.service.VectorDeadLetterAsyncTaskAdapter;
import com.enterprise.kb.vector.service.VectorDeadLetterBatchService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P2-29】死信批量任务适配层单元测试。
 *
 * <p>覆盖：创建任务并绑定 {@code VECTOR_DL + kbId}、子类型上下文写入、执行锁被占用时的兜底、
 * 底层老任务被"带取消信号"调用、以及镜像线程把老快照进度上报到任务中心。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P2-29：死信批量任务接入适配层")
@org.junit.jupiter.api.Tag("unit")
class VectorDeadLetterAsyncTaskAdapterTest {

    private static final Long KB_ID = 42L;

    private final VectorDeadLetterBatchService batchService = mock(VectorDeadLetterBatchService.class);

    private final VectorDeleteDeadLetterMapper deadLetterMapper = mock(VectorDeleteDeadLetterMapper.class);

    private final AsyncTaskService asyncTaskService = mock(AsyncTaskService.class);

    private final VectorDeadLetterAsyncProperties properties = new VectorDeadLetterAsyncProperties();

    private VectorDeadLetterAsyncTaskAdapter adapter;

    @BeforeEach
    void setUp() {
        properties.setMirrorIntervalMs(20L);
        properties.setMirrorTimeoutMs(2000L);
        adapter = new VectorDeadLetterAsyncTaskAdapter(batchService, deadLetterMapper, asyncTaskService,
                properties, new ObjectMapper());
        adapter.init();
    }

    @AfterEach
    void tearDown() {
        adapter.shutdown();
    }

    /**
     * 构造死信记录。
     *
     * @param id   死信ID
     * @param kbId 知识库ID
     * @return 记录
     */
    private VectorDeleteDeadLetter deadLetter(long id, Long kbId) {
        VectorDeleteDeadLetter record = new VectorDeleteDeadLetter();
        record.setId(id);
        record.setKbId(kbId);
        return record;
    }

    /**
     * 构造老任务快照。
     *
     * @param status    状态
     * @param processed 已处理
     * @param failed    失败数
     * @return 快照
     */
    private VectorDeadLetterBatchTask legacy(String status, int processed, int failed) {
        VectorDeadLetterBatchTask task = new VectorDeadLetterBatchTask();
        task.setTaskId("legacy-1");
        task.setType(VectorDeadLetterBatchTask.TYPE_ARCHIVE);
        task.setStatus(status);
        task.setTotal(3);
        task.setProcessed(processed);
        task.setSuccess(processed - failed);
        task.setFailed(failed);
        task.setSkipped(0);
        return task;
    }

    @Test
    @DisplayName("TC-A1：批量归档创建任务中心记录（VECTOR_DL+kbId）、写入子类型上下文并带取消信号调用老逻辑")
    void shouldCreateTaskWithResourceBinding() {
        when(deadLetterMapper.selectBatchIds(anyList()))
                .thenReturn(List.of(deadLetter(101L, KB_ID), deadLetter(102L, KB_ID)));
        when(asyncTaskService.startRun(eq(AsyncTaskType.VECTOR_DL_BATCH), eq(AsyncTaskResourceType.VECTOR_DL),
                eq(KB_ID), eq(KB_ID), anyList(), anyInt()))
                .thenReturn(new AsyncTaskService.AsyncTaskHandle("async-1", "token-1"));
        when(batchService.startArchive(anyList(), any(BooleanSupplier.class)))
                .thenReturn(legacy(VectorDeadLetterBatchTask.STATUS_RUNNING, 1, 0));
        when(batchService.status("legacy-1"))
                .thenReturn(legacy(VectorDeadLetterBatchTask.STATUS_RUNNING, 1, 0),
                        legacy(VectorDeadLetterBatchTask.STATUS_COMPLETED, 2, 0));

        VectorDeadLetterBatchTask result = adapter.batchArchive(List.of(101L, 102L));

        assertThat(result.getAsyncTaskId()).isEqualTo("async-1");
        assertThat(result.getMessage()).contains("异步任务中心");

        // 子类型上下文写入（复用 doc_ids 承载）
        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        verify(asyncTaskService).attachContext(eq("async-1"), payload.capture());
        assertThat(payload.getValue()).contains("ARCHIVE");

        // 老逻辑被带取消信号调用（底层零改动，只是多了一个可选参数）
        verify(batchService).startArchive(anyList(), any(BooleanSupplier.class));
        // 镜像线程最终会把终态回写到任务中心
        verify(asyncTaskService, timeout(1500)).markFinished(eq("async-1"), eq(2), eq(0), anyString());
        verify(asyncTaskService, timeout(1500)).finishRun(eq("async-1"), eq("token-1"));
    }

    @Test
    @DisplayName("TC-A2：执行锁被占用时不做任何底层操作，任务记录直接结束并给出提示")
    void shouldSkipWhenLockBusy() {
        when(deadLetterMapper.selectBatchIds(anyList())).thenReturn(List.of(deadLetter(201L, KB_ID)));
        when(asyncTaskService.startRun(anyString(), anyString(), any(), any(), anyList(), anyInt()))
                .thenReturn(new AsyncTaskService.AsyncTaskHandle("async-busy", null));

        VectorDeadLetterBatchTask result = adapter.batchRetry(List.of(201L));

        assertThat(result.getAsyncTaskId()).isEqualTo("async-busy");
        assertThat(result.getMessage()).contains("执行锁被占用");
        verify(batchService, never()).startRetry(anyList(), any(BooleanSupplier.class));
        verify(asyncTaskService).markFinished(eq("async-busy"), eq(0), eq(0), anyString());
    }

    @Test
    @DisplayName("TC-A3：跨库批量（kbId 不一致）不绑定资源 → 按全局任务处理（仅管理员可见）")
    void shouldNotBindResourceForCrossKbBatch() {
        when(deadLetterMapper.selectBatchIds(anyList()))
                .thenReturn(List.of(deadLetter(301L, KB_ID), deadLetter(302L, 99L)));
        when(asyncTaskService.startRun(anyString(), any(), any(), any(), anyList(), anyInt()))
                .thenReturn(new AsyncTaskService.AsyncTaskHandle("async-global", "token-2"));
        when(batchService.startRemove(anyList(), any(BooleanSupplier.class)))
                .thenReturn(legacy(VectorDeadLetterBatchTask.STATUS_RUNNING, 1, 0));
        when(batchService.status("legacy-1")).thenReturn(legacy(VectorDeadLetterBatchTask.STATUS_COMPLETED, 2, 0));

        adapter.batchRemove(List.of(301L, 302L));

        // 适配层始终声明 VECTOR_DL 资源类型；跨库时 kbId 为空 → 归一化为全局任务（仅管理员可见）
        verify(asyncTaskService).startRun(eq(AsyncTaskType.VECTOR_DL_BATCH), eq(AsyncTaskResourceType.VECTOR_DL),
                eq(null), eq(null), anyList(), eq(2));
        verify(asyncTaskService, timeout(1500)).markFinished(eq("async-global"), anyInt(), anyInt(), anyString());
    }

    @Test
    @DisplayName("TC-A4：镜像线程按老快照进度变化上报，且取消后不再回写终态")
    void shouldMirrorProgressAndRespectCancel() {
        when(deadLetterMapper.selectBatchIds(anyList())).thenReturn(List.of(deadLetter(401L, KB_ID)));
        when(asyncTaskService.startRun(anyString(), any(), any(), any(), anyList(), anyInt()))
                .thenReturn(new AsyncTaskService.AsyncTaskHandle("async-mirror", "token-3"));
        when(batchService.startArchive(anyList(), any(BooleanSupplier.class)))
                .thenReturn(legacy(VectorDeadLetterBatchTask.STATUS_RUNNING, 0, 0));
        when(batchService.status("legacy-1")).thenReturn(
                legacy(VectorDeadLetterBatchTask.STATUS_RUNNING, 10, 1),
                legacy(VectorDeadLetterBatchTask.STATUS_COMPLETED, 20, 2));
        when(asyncTaskService.isCancelled("async-mirror")).thenReturn(false);

        adapter.batchArchive(List.of(401L));

        // 进度随快照变化上报（10 → 老快照每 10 条持久化一次）
        verify(asyncTaskService, timeout(2000).atLeastOnce()).reportProgress(eq("async-mirror"), eq(10), eq(1));
        verify(asyncTaskService, timeout(2000)).markFinished(eq("async-mirror"), eq(20), eq(2), anyString());

        // 取消路径：任务中心已取消 → 只释放执行锁，不回写终态
        when(batchService.status("legacy-1")).thenReturn(legacy(VectorDeadLetterBatchTask.STATUS_RUNNING, 5, 0));
        when(asyncTaskService.startRun(anyString(), any(), any(), any(), anyList(), anyInt()))
                .thenReturn(new AsyncTaskService.AsyncTaskHandle("async-cancel", "token-4"));
        when(asyncTaskService.isCancelled("async-cancel")).thenReturn(true);
        when(batchService.startArchive(anyList(), any(BooleanSupplier.class)))
                .thenReturn(legacy(VectorDeadLetterBatchTask.STATUS_RUNNING, 0, 0));
        adapter.batchArchive(List.of(401L));

        verify(asyncTaskService, timeout(2000)).finishRun(eq("async-cancel"), eq("token-4"));
        verify(asyncTaskService, never()).markFinished(eq("async-cancel"), anyInt(), anyInt(), anyString());
    }

    @Test
    @DisplayName("TC-A5：老快照不可用时任务记录标记失败（避免一直挂在 RUNNING）")
    void shouldFailWhenLegacySnapshotMissing() {
        when(deadLetterMapper.selectBatchIds(anyList())).thenReturn(List.of(deadLetter(501L, KB_ID)));
        when(asyncTaskService.startRun(anyString(), any(), any(), any(), anyList(), anyInt()))
                .thenReturn(new AsyncTaskService.AsyncTaskHandle("async-lost", "token-5"));
        when(batchService.startArchive(anyList(), any(BooleanSupplier.class)))
                .thenReturn(legacy(VectorDeadLetterBatchTask.STATUS_RUNNING, 0, 0));
        when(batchService.status("legacy-1")).thenThrow(new com.enterprise.kb.common.exception.BusinessException(
                com.enterprise.kb.common.api.ResultCode.RESOURCE_NOT_FOUND, "任务不存在或已过期"));

        adapter.batchArchive(List.of(501L));

        verify(asyncTaskService, timeout(2000)).markFailed(eq("async-lost"), eq(0), eq(0), any(Throwable.class));
        verify(asyncTaskService, timeout(2000)).finishRun(eq("async-lost"), eq("token-5"));
    }

}
