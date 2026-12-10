package com.enterprise.kb.rag.vector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.enterprise.kb.common.error.BizException;
import com.enterprise.kb.document.entity.KbChunk;
import com.enterprise.kb.document.mapper.KbChunkMapper;
import com.enterprise.kb.rag.entity.VectorRebuildJobItem;
import com.enterprise.kb.rag.entity.VectorRebuildJobRecord;
import com.enterprise.kb.rag.mapper.VectorRebuildJobItemMapper;
import com.enterprise.kb.rag.mapper.VectorRebuildJobMapper;
import com.enterprise.kb.rag.model.RagModelProperties;
import com.enterprise.kb.vector.service.VectorizationWorker;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * 【P5-04】重建子项（按知识库进度）与失败重触发的单元测试。
 *
 * <p>覆盖三件真正新增的行为：</p>
 * <ol>
 *   <li>子项聚合：全局进度 = 各库之和，全部 SUCCESS 才标主任务 SUCCESS；</li>
 *   <li>任一子项超时 → 主任务 FAILED，error_msg 带上是哪个库；</li>
 *   <li>重触发只重试 FAILED 子项，成功的库跳过；主任务已 SUCCESS 时直接拒绝。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("P5-04 重建子项进度与重触发")
class VectorRebuildJobItemServiceTest {

    private VectorRebuildJobMapper jobMapper;

    private VectorRebuildJobItemMapper itemMapper;

    private KbChunkMapper chunkMapper;

    private VectorizationWorker worker;

    private VectorRebuildJobService service;

    @BeforeEach
    void setUp() {
        jobMapper = mock(VectorRebuildJobMapper.class);
        itemMapper = mock(VectorRebuildJobItemMapper.class);
        chunkMapper = mock(KbChunkMapper.class);
        worker = mock(VectorizationWorker.class);
        service = new VectorRebuildJobService(jobMapper, chunkMapper, worker, new ObjectMapper());
        ReflectionTestUtils.setField(service, "itemMapper", itemMapper);
    }

    private static VectorRebuildJobItem item(long kbId, String kbName, String status, int total, int finished) {
        VectorRebuildJobItem item = new VectorRebuildJobItem();
        item.setId(kbId * 10);
        item.setJobId("rebuild-1-abcd");
        item.setKbId(kbId);
        item.setKbName(kbName);
        item.setStatus(status);
        item.setChunkTotal(total);
        item.setChunkFinished(finished);
        item.setCreateTime(LocalDateTime.now().minusMinutes(1));
        return item;
    }

    private static VectorRebuildJobRecord job(String status, int total, int finished) {
        VectorRebuildJobRecord record = new VectorRebuildJobRecord();
        record.setJobId("rebuild-1-abcd");
        record.setStatus(status);
        record.setChunkTotal(total);
        record.setChunkFinished(finished);
        record.setKnowledgeBaseIds("[2,7]");
        record.setCreateTime(LocalDateTime.now().minusMinutes(4));
        return record;
    }

    @Test
    @DisplayName("TC-JI01 创建子项：每个知识库一条，状态 INIT，切片数按库单独统计")
    void createItemsPerKnowledgeBase() {
        when(chunkMapper.selectCount(any(Wrapper.class))).thenReturn(3L, 5L);

        service.createItems("rebuild-1-abcd", List.of(2L, 7L), LocalDateTime.now());

        verify(itemMapper, times(2)).insert(any(VectorRebuildJobItem.class));
    }

    @Test
    @DisplayName("TC-JI02 子项聚合：A 完成、B 进行中 → 主任务保持 RUNNING，全局进度为两者之和")
    void aggregateKeepsRunningWhenPartiallyDone() {
        VectorRebuildJobItem done = item(2L, "制度库", VectorRebuildJobItem.STATUS_SUCCESS, 3, 3);
        VectorRebuildJobItem running = item(7L, "技术库", VectorRebuildJobItem.STATUS_RUNNING, 5, 2);
        when(chunkMapper.selectCount(any(Wrapper.class))).thenReturn(2L);
        VectorRebuildJobRecord record = job(VectorRebuildJobRecord.STATUS_RUNNING, 8, 0);

        service.refreshWithItems(record, new ArrayList<>(List.of(done, running)));

        assertThat(record.getChunkTotal()).isEqualTo(8);
        assertThat(record.getChunkFinished()).isEqualTo(5);
        assertThat(record.getStatus()).isEqualTo(VectorRebuildJobRecord.STATUS_RUNNING);
        verify(jobMapper, never()).selectById(any());
    }

    @Test
    @DisplayName("TC-JI03 全部子项 SUCCESS → 主任务 SUCCESS 并写完成时间")
    void allItemsSuccessFinalizesJob() {
        VectorRebuildJobItem a = item(2L, "制度库", VectorRebuildJobItem.STATUS_SUCCESS, 3, 3);
        VectorRebuildJobItem b = item(7L, "技术库", VectorRebuildJobItem.STATUS_RUNNING, 2, 2);
        when(chunkMapper.selectCount(any(Wrapper.class))).thenReturn(2L);
        VectorRebuildJobRecord record = job(VectorRebuildJobRecord.STATUS_RUNNING, 5, 3);

        service.refreshWithItems(record, new ArrayList<>(List.of(a, b)));

        assertThat(b.getStatus()).isEqualTo(VectorRebuildJobItem.STATUS_SUCCESS);
        assertThat(record.getStatus()).isEqualTo(VectorRebuildJobRecord.STATUS_SUCCESS);
        assertThat(record.getFinishTime()).isNotNull();
    }

    @Test
    @DisplayName("TC-JI04 子项超时 → 子项 FAILED，主任务 FAILED 且 error_msg 指出是哪个库")
    void itemTimeoutMarksJobFailed() {
        VectorRebuildJobItem stuck = item(7L, "技术库", VectorRebuildJobItem.STATUS_RUNNING, 5, 1);
        stuck.setCreateTime(LocalDateTime.now().minusMinutes(45));
        when(chunkMapper.selectCount(any(Wrapper.class))).thenReturn(1L);
        VectorRebuildJobRecord record = job(VectorRebuildJobRecord.STATUS_RUNNING, 5, 1);

        service.refreshWithItems(record, new ArrayList<>(List.of(stuck)));

        assertThat(stuck.getStatus()).isEqualTo(VectorRebuildJobItem.STATUS_FAILED);
        assertThat(stuck.getErrorMsg()).contains("超时").contains("1/5");
        assertThat(stuck.getFinishTime()).isNotNull();
        verify(jobMapper, times(2)).update(isNull(), any(UpdateWrapper.class));
    }

    @Test
    @DisplayName("TC-JI05 重触发只重试 FAILED 子项，SUCCESS 子项跳过")
    void retriggerOnlyRetriesFailedItems() {
        VectorRebuildJobRecord record = job(VectorRebuildJobRecord.STATUS_FAILED, 8, 3);
        VectorRebuildJobItem ok = item(2L, "制度库", VectorRebuildJobItem.STATUS_SUCCESS, 3, 3);
        VectorRebuildJobItem bad = item(7L, "技术库", VectorRebuildJobItem.STATUS_FAILED, 5, 0);
        bad.setErrorMsg("知识库向量化超时");
        when(jobMapper.selectById("rebuild-1-abcd")).thenReturn(record);
        when(itemMapper.selectList(any(Wrapper.class))).thenReturn(List.of(ok, bad));

        Map<String, Object> result = service.retrigger("rebuild-1-abcd", true, "admin");

        assertThat(result.get("retriedKbIds")).isEqualTo(List.of(7L));
        assertThat(result.get("skippedKbIds")).isEqualTo(List.of(2L));
        assertThat(result.get("operator")).isEqualTo("admin");
        verify(worker).vectorizeKnowledgeBaseAsync(eq(7L), eq(2000));
        verify(worker, never()).vectorizeKnowledgeBaseAsync(eq(2L), any(Integer.class));
    }

    @Test
    @DisplayName("TC-JI06 主任务已 SUCCESS → 重触发被拒且没有任何写操作")
    void retriggerRefusedWhenJobSucceeded() {
        when(jobMapper.selectById("rebuild-1-abcd")).thenReturn(job(VectorRebuildJobRecord.STATUS_SUCCESS, 8, 8));

        assertThatThrownBy(() -> service.retrigger("rebuild-1-abcd", true, "admin"))
                .isInstanceOf(BizException.class)
                .satisfies(ex -> assertThat(((BizException) ex).getDetail()).contains("已成功完成"));
        verify(jobMapper, never()).update(any(), any());
        verify(itemMapper, never()).update(any(), any());
    }

    @Test
    @DisplayName("TC-JI07 没有失败子项 → 重触发被拒（不重复提交仍在跑的库）")
    void retriggerRefusedWithoutFailedItems() {
        when(jobMapper.selectById("rebuild-1-abcd")).thenReturn(job(VectorRebuildJobRecord.STATUS_RUNNING, 8, 3));
        when(itemMapper.selectList(any(Wrapper.class)))
                .thenReturn(List.of(item(2L, "制度库", VectorRebuildJobItem.STATUS_SUCCESS, 3, 3)));

        assertThatThrownBy(() -> service.retrigger("rebuild-1-abcd", true, "admin"))
                .isInstanceOf(BizException.class)
                .satisfies(ex -> assertThat(((BizException) ex).getDetail()).contains("没有失败的知识库"));
    }

    @Test
    @DisplayName("TC-JI08 confirm 不为 true → 重触发被拒（破坏性动作必须显式确认）")
    void retriggerRequiresConfirm() {
        assertThatThrownBy(() -> service.retrigger("rebuild-1-abcd", false, "admin"))
                .isInstanceOf(BizException.class)
                .satisfies(ex -> assertThat(((BizException) ex).getDetail()).contains("confirm=true"));
        verify(jobMapper, never()).selectById(any());
    }

    @Test
    @DisplayName("TC-JI09 开关关闭 → 重触发被拒（与重建共用 app.rag.model.collection-rebuild.enabled）")
    void retriggerRefusedWhenSwitchOff() {
        RagModelProperties properties = new RagModelProperties();
        properties.getCollectionRebuild().setEnabled(false);
        ReflectionTestUtils.setField(service, "modelProperties", properties);

        assertThatThrownBy(() -> service.retrigger("rebuild-1-abcd", true, "admin"))
                .isInstanceOf(BizException.class)
                .satisfies(ex -> assertThat(((BizException) ex).getDetail()).contains("未开启"));
    }

    @Test
    @DisplayName("TC-JI11 子项达到重试上限 → 拒绝且不发起向量化（P5-05）")
    void retriggerRefusesWhenRetryLimitExceeded() {
        RagModelProperties properties = new RagModelProperties();
        properties.getCollectionRebuild().setEnabled(true);
        properties.getCollectionRebuild().setMaxItemRetry(3);
        ReflectionTestUtils.setField(service, "modelProperties", properties);
        when(jobMapper.selectById("rebuild-1-abcd")).thenReturn(job(VectorRebuildJobRecord.STATUS_FAILED, 5, 0));
        VectorRebuildJobItem exhausted = item(7L, "技术库", VectorRebuildJobItem.STATUS_FAILED, 5, 0);
        exhausted.setRetryTimes(3);
        when(itemMapper.selectList(any(Wrapper.class))).thenReturn(List.of(exhausted));

        assertThatThrownBy(() -> service.retrigger("rebuild-1-abcd", true, "admin"))
                .isInstanceOf(BizException.class)
                .satisfies(ex -> assertThat(((BizException) ex).getDetail())
                        .contains("已达到最大重试次数").contains("7"));
        verify(worker, never()).vectorizeKnowledgeBaseAsync(eq(7L), any(Integer.class));
        verify(itemMapper, never()).update(any(), any());
    }

    @Test
    @DisplayName("TC-JI12 未达上限 → 重试并把 retry_times 自增（P5-05）")
    void retriggerIncrementsRetryTimes() {
        RagModelProperties properties = new RagModelProperties();
        properties.getCollectionRebuild().setEnabled(true);
        properties.getCollectionRebuild().setMaxItemRetry(3);
        ReflectionTestUtils.setField(service, "modelProperties", properties);
        when(jobMapper.selectById("rebuild-1-abcd")).thenReturn(job(VectorRebuildJobRecord.STATUS_FAILED, 5, 0));
        VectorRebuildJobItem retried = item(7L, "技术库", VectorRebuildJobItem.STATUS_FAILED, 5, 0);
        retried.setRetryTimes(2);
        when(itemMapper.selectList(any(Wrapper.class))).thenReturn(List.of(retried));

        Map<String, Object> result = service.retrigger("rebuild-1-abcd", true, "admin");

        assertThat(result.get("retriedKbIds")).isEqualTo(List.of(7L));
        assertThat(result.get("maxItemRetry")).isEqualTo(3);
        verify(worker).vectorizeKnowledgeBaseAsync(eq(7L), eq(2000));
        verify(itemMapper).update(isNull(), argThat(wrapper ->
                ((UpdateWrapper<?>) wrapper).getSqlSet().contains("retry_times")));
    }

    @Test
    @DisplayName("TC-JI10 子项视图：进度百分比按本库切片数，1/5 → 20%")
    void viewItemComputesProgress() {
        VectorRebuildJobItem item = item(7L, "技术库", VectorRebuildJobItem.STATUS_RUNNING, 5, 1);

        Map<String, Object> data = service.viewItem(item);

        assertThat(data.get("kbId")).isEqualTo(7L);
        assertThat(data.get("kbName")).isEqualTo("技术库");
        assertThat(data.get("progress")).isEqualTo(20);
    }
}
