package com.enterprise.kb.rag.vector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.enterprise.kb.document.mapper.KbChunkMapper;
import com.enterprise.kb.rag.entity.VectorRebuildJobRecord;
import com.enterprise.kb.rag.mapper.VectorRebuildJobMapper;
import com.enterprise.kb.vector.service.VectorizationWorker;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * 【P5-03】重建任务账本的单元测试。
 *
 * <p>重点覆盖 P5-03 真正新增的三件事：</p>
 * <ol>
 *   <li>任务创建即落库（RUNNING + 切片总数 + 库列表 JSON）；</li>
 *   <li>watchdog 回算：全部完成 → SUCCESS；超时未完成 → FAILED（不留僵尸 RUNNING）；</li>
 *   <li>重启恢复：INIT/RUNNING 任务重新提交向量化，终态任务不重跑。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("P5-03 向量重建任务账本")
class VectorRebuildJobServiceTest {

    private VectorRebuildJobMapper jobMapper;

    private KbChunkMapper chunkMapper;

    private VectorizationWorker worker;

    private VectorRebuildJobService service;

    @BeforeEach
    void setUp() {
        jobMapper = mock(VectorRebuildJobMapper.class);
        chunkMapper = mock(KbChunkMapper.class);
        worker = mock(VectorizationWorker.class);
        service = new VectorRebuildJobService(jobMapper, chunkMapper, worker, new ObjectMapper());
    }

    @Test
    @DisplayName("TC-JB01 创建任务即落库：RUNNING + 切片总数 + 库列表 JSON")
    void createPersistsRunningJob() {
        VectorRebuildJobRecord created = service.create("rebuild-1-abcd1234", 512, List.of(2L, 7L), 9, "admin");

        assertThat(created.getJobId()).isEqualTo("rebuild-1-abcd1234");
        assertThat(created.getStatus()).isEqualTo(VectorRebuildJobRecord.STATUS_RUNNING);
        assertThat(created.getChunkTotal()).isEqualTo(9);
        assertThat(created.getChunkFinished()).isZero();
        assertThat(created.getTargetDimension()).isEqualTo(512);
        assertThat(created.getKnowledgeBaseIds()).isEqualTo("[2,7]");
        assertThat(created.getTriggerUser()).isEqualTo("admin");
        assertThat(created.getConfirm()).isTrue();
        assertThat(created.getCreateTime()).isNotNull();
        verify(jobMapper).insert(created);
    }

    @Test
    @DisplayName("TC-JB02 落库失败不抛异常（集合已经重建了，账本缺失只影响追溯）")
    void createSwallowsPersistenceFailure() {
        when(jobMapper.insert(any(VectorRebuildJobRecord.class))).thenThrow(new IllegalStateException("db down"));

        VectorRebuildJobRecord created = service.create("rebuild-2-abcd", 512, List.of(2L), 3, "admin");

        assertThat(created.getJobId()).isEqualTo("rebuild-2-abcd");
    }

    @Test
    @DisplayName("TC-JB03 查询：空白 ID 直接返回 null，不查库")
    void getBlankJobIdReturnsNull() {
        assertThat(service.get(" ")).isNull();
        assertThat(service.get(null)).isNull();
        verify(jobMapper, never()).selectById(any());
    }

    @Test
    @DisplayName("TC-JB04 视图：进度按已完成/总数换算，终态且总数为 0 记 100%")
    void viewComputesProgress() {
        VectorRebuildJobRecord running = job("rebuild-3", VectorRebuildJobRecord.STATUS_RUNNING, 3, 10);
        Map<String, Object> runningView = service.view(running);
        assertThat(runningView.get("progress")).isEqualTo(30);
        assertThat(runningView.get("knowledgeBaseIds")).isEqualTo(List.of(2L, 7L));
        assertThat((Long) runningView.get("durationMs")).isGreaterThanOrEqualTo(0L);

        VectorRebuildJobRecord emptyDone = job("rebuild-4", VectorRebuildJobRecord.STATUS_SUCCESS, 0, 0);
        assertThat(service.view(emptyDone).get("progress")).isEqualTo(100);
    }

    @Test
    @DisplayName("TC-JB05 watchdog：全部切片完成 → SUCCESS 并记录结束时间")
    void refreshMarksSuccessWhenAllChunksDone() {
        VectorRebuildJobRecord running = job("rebuild-5", VectorRebuildJobRecord.STATUS_RUNNING, 0, 4);
        running.setCreateTime(LocalDateTime.now().minusMinutes(2));
        when(chunkMapper.selectCount(any(Wrapper.class))).thenReturn(4L);

        service.refreshOne(running);

        assertThat(running.getStatus()).isEqualTo(VectorRebuildJobRecord.STATUS_SUCCESS);
        assertThat(running.getFinishTime()).isNotNull();
        ArgumentCaptor<Wrapper> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(jobMapper).update(isNull(), captor.capture());
        assertThat(asUpdate(captor.getValue()).getSqlSet())
                .contains("status").contains("chunk_finished");
    }

    @Test
    @DisplayName("TC-JB06 watchdog：超过 30 分钟仍未完成 → FAILED，错误文案含进度")
    void refreshMarksFailedWhenJobTimeout() {
        VectorRebuildJobRecord running = job("rebuild-6", VectorRebuildJobRecord.STATUS_RUNNING, 1, 10);
        running.setCreateTime(LocalDateTime.now().minusMinutes(31));
        when(chunkMapper.selectCount(any(Wrapper.class))).thenReturn(1L);

        service.refreshOne(running);

        ArgumentCaptor<Wrapper> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(jobMapper, org.mockito.Mockito.atLeast(2)).update(isNull(), captor.capture());
        assertThat(captor.getAllValues())
                .anySatisfy(wrapper -> assertThat(asUpdate(wrapper).getSqlSet()).contains("status"))
                .anySatisfy(wrapper -> assertThat(asUpdate(wrapper).getParamNameValuePairs().values())
                        .anySatisfy(value -> assertThat(String.valueOf(value)).contains("超时未完成")));
    }

    @Test
    @DisplayName("TC-JB07 重启恢复：RUNNING 任务按库重新提交向量化；终态任务不重跑")
    void recoverUnfinishedRetriggersRunningJobs() {
        VectorRebuildJobRecord running = job("rebuild-7", VectorRebuildJobRecord.STATUS_RUNNING, 0, 5);
        VectorRebuildJobRecord done = job("rebuild-8", VectorRebuildJobRecord.STATUS_SUCCESS, 5, 5);
        when(jobMapper.selectList(any(Wrapper.class))).thenReturn(List.of(running, done));

        int recovered = service.recoverUnfinished();

        assertThat(recovered).isEqualTo(1);
        verify(worker).vectorizeKnowledgeBaseAsync(2L, 2000);
        verify(worker).vectorizeKnowledgeBaseAsync(7L, 2000);
        verify(worker, never()).vectorizeKnowledgeBaseAsync(3L, 2000);
    }

    @Test
    @DisplayName("TC-JB08 统计已完成切片：查询异常按 0 处理（回算失败不能让 watchdog 崩）")
    void countFinishedChunksSwallowsException() {
        when(chunkMapper.selectCount(any(Wrapper.class))).thenThrow(new IllegalStateException("db down"));

        assertThat(service.countFinishedChunks(List.of(2L))).isZero();
        assertThat(service.countFinishedChunks(List.of())).isZero();
        assertThat(service.countTotalChunks(List.of())).isZero();
    }

    @Test
    @DisplayName("TC-JB09 失败原因截断到 500 字符（与表定义一致）")
    void markFailedTruncatesError() {
        String longError = "x".repeat(800);

        service.markFailed("rebuild-9", longError);

        ArgumentCaptor<Wrapper> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(jobMapper).update(isNull(), captor.capture());
        assertThat(asUpdate(captor.getValue()).getParamNameValuePairs().values())
                .anySatisfy(value -> assertThat(String.valueOf(value)).hasSize(500));
    }

    /** 造一条任务记录。 */
    private static VectorRebuildJobRecord job(String jobId, String status, int finished, int total) {
        VectorRebuildJobRecord record = new VectorRebuildJobRecord();
        record.setJobId(jobId);
        record.setStatus(status);
        record.setChunkFinished(finished);
        record.setChunkTotal(total);
        record.setTargetDimension(512);
        record.setKnowledgeBaseIds("[2,7]");
        record.setConfirm(Boolean.TRUE);
        record.setTriggerUser("admin");
        record.setCreateTime(LocalDateTime.now().minusMinutes(5));
        record.setUpdateTime(LocalDateTime.now().minusMinutes(1));
        return record;
    }

    /** 捕获到的 Wrapper 统一转成 UpdateWrapper，便于断言 SET 子句与参数。 */
    @SuppressWarnings("unchecked")
    private static UpdateWrapper<VectorRebuildJobRecord> asUpdate(Wrapper<?> wrapper) {
        return (UpdateWrapper<VectorRebuildJobRecord>) wrapper;
    }
}
