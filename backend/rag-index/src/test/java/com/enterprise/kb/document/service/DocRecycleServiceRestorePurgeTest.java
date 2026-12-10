package com.enterprise.kb.document.service;

import com.enterprise.kb.async.service.AsyncTaskService;
import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.storage.FileStorage;
import com.enterprise.kb.document.config.DocRecycleProperties;
import com.enterprise.kb.document.dto.DocRecycleBatchTask;
import com.enterprise.kb.document.dto.DocRecycleCompensationResult;
import com.enterprise.kb.document.dto.DocRecycleItemResponse;
import com.enterprise.kb.document.dto.DocRecycleOpsSummary;
import com.enterprise.kb.document.entity.KbChunk;
import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.mapper.KbChunkMapper;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.document.store.DocRecycleBatchStore;
import com.enterprise.kb.knowledgebase.entity.KnowledgeBase;
import com.enterprise.kb.knowledgebase.mapper.KnowledgeBaseMapper;
import com.enterprise.kb.knowledgebase.service.KbCountRecalcService;
import com.enterprise.kb.vector.service.VectorDeleteService;
import com.enterprise.kb.vector.service.VectorizationWorker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 【P6-02/D7】回收站服务层用例：恢复必须重建向量、过期清理只清过期数据、运维摘要口径正确。
 *
 * <p>T-001 缺陷现象：删除时物理销毁切片/向量/文件，回收站只剩元数据壳子，
 * 恢复后文档检索不到。本用例锁定修复后的行为：删除保留数据、恢复重建向量、
 * 物理清理只发生在过期且显式删除的数据上。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("P6-02/D7 回收站恢复与过期清理")
class DocRecycleServiceRestorePurgeTest {

    private static final Long DOC_ID = 7001L;
    private static final Long KB_ID = 88L;

    private KbDocumentMapper documentMapper;
    private KnowledgeBaseMapper knowledgeBaseMapper;
    private KbCountRecalcService countRecalcService;
    private DocRecycleBatchStore batchStore;
    private AsyncTaskService asyncTaskService;
    private KbChunkMapper chunkMapper;
    private VectorizationWorker vectorizationWorker;
    private VectorDeleteService vectorDeleteService;
    private FileStorage fileStorage;
    private DocRecycleProperties properties;
    private DocRecycleService service;

    @BeforeEach
    void setUp() {
        documentMapper = mock(KbDocumentMapper.class);
        knowledgeBaseMapper = mock(KnowledgeBaseMapper.class);
        countRecalcService = mock(KbCountRecalcService.class);
        batchStore = mock(DocRecycleBatchStore.class);
        asyncTaskService = mock(AsyncTaskService.class);
        chunkMapper = mock(KbChunkMapper.class);
        vectorizationWorker = mock(VectorizationWorker.class);
        vectorDeleteService = mock(VectorDeleteService.class);
        fileStorage = mock(FileStorage.class);
        properties = new DocRecycleProperties();
        service = new DocRecycleService(documentMapper, knowledgeBaseMapper, countRecalcService,
                batchStore, asyncTaskService, chunkMapper, vectorizationWorker,
                vectorDeleteService, fileStorage, properties);
    }

    @Test
    @DisplayName("TC-D7-01 恢复已删除文档：回填元数据、重置切片向量状态并同步重建向量")
    void restoreRebuildsVectors() {
        KbDocument deleted = deletedDocument();
        when(documentMapper.selectDeletedById(DOC_ID)).thenReturn(deleted);
        when(knowledgeBaseMapper.selectById(KB_ID)).thenReturn(knowledgeBase());
        when(documentMapper.restoreDeleted(DOC_ID)).thenReturn(1);
        when(vectorizationWorker.revectorizeDocument(DOC_ID)).thenReturn(true);
        when(documentMapper.countAliveByKbId(KB_ID)).thenReturn(3L);

        DocRecycleBatchTask task = service.restoreOne(DOC_ID);

        verify(documentMapper).restoreDeleted(DOC_ID);
        verify(chunkMapper).resetVectorStatusByDocId(DOC_ID);
        verify(vectorizationWorker).revectorizeDocument(DOC_ID);
        verify(countRecalcService).recalcSingle(KB_ID);
        verify(batchStore).save(any(DocRecycleBatchTask.class));
        assertThat(task.getSuccess()).isEqualTo(1);
        assertThat(task.getFailed()).isZero();
        assertThat(task.getResults()).hasSize(1);
        assertThat(task.getResults().get(0).getMessage())
                .contains("向量已重建")
                .contains("存活文档 3 篇");
    }

    @Test
    @DisplayName("TC-D7-02 恢复时向量重建未完成：元数据仍恢复，结果说明标注未完成")
    void restoreReportsVectorPending() {
        when(documentMapper.selectDeletedById(DOC_ID)).thenReturn(deletedDocument());
        when(knowledgeBaseMapper.selectById(KB_ID)).thenReturn(knowledgeBase());
        when(documentMapper.restoreDeleted(DOC_ID)).thenReturn(1);
        when(vectorizationWorker.revectorizeDocument(DOC_ID)).thenReturn(false);

        DocRecycleBatchTask task = service.restoreOne(DOC_ID);

        assertThat(task.getSuccess()).isEqualTo(1);
        assertThat(task.getResults().get(0).getMessage()).contains("向量重建未完成");
    }

    @Test
    @DisplayName("TC-D7-03 所属知识库已删除时禁止恢复：不触碰文档行，失败原因明确")
    void restoreRejectedWhenKnowledgeBaseGone() {
        when(documentMapper.selectDeletedById(DOC_ID)).thenReturn(deletedDocument());

        DocRecycleBatchTask task = service.restoreOne(DOC_ID);

        verify(documentMapper, never()).restoreDeleted(anyLong());
        verify(vectorizationWorker, never()).revectorizeDocument(anyLong());
        assertThat(task.getFailed()).isEqualTo(1);
        assertThat(task.getResults().get(0).getMessage()).contains("所属知识库已删除");
    }

    @Test
    @DisplayName("TC-D7-04 过期清理：删除向量/切片/对象/元数据，截止时间按保留天数计算")
    void purgeExpiredPurgesOnlyExpiredDocuments() {
        KbDocument expired = deletedDocument();
        expired.setObjectKey("kb/88/202601/deadbeef.pdf");
        KbChunk chunk = new KbChunk();
        chunk.setId(11L);
        chunk.setDocId(DOC_ID);
        chunk.setKbId(KB_ID);
        when(documentMapper.pageExpired(any(LocalDateTime.class), anyInt())).thenReturn(List.of(expired));
        when(chunkMapper.selectList(any())).thenReturn(List.of(chunk));
        when(chunkMapper.deleteByDocId(DOC_ID)).thenReturn(1);
        when(documentMapper.purgeDeleted(DOC_ID)).thenReturn(1);

        int purged = service.purgeExpired();

        assertThat(purged).isEqualTo(1);
        ArgumentCaptor<LocalDateTime> cutoff = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(documentMapper).pageExpired(cutoff.capture(), anyInt());
        LocalDateTime expectedCutoff = LocalDateTime.now().minusDays(properties.effectiveRetentionDays());
        assertThat(cutoff.getValue()).isBetween(expectedCutoff.minusMinutes(1), expectedCutoff.plusMinutes(1));
        verify(vectorDeleteService).vectorBatchDelete(eq(DOC_ID), eq(KB_ID), eq(List.of(11L)));
        verify(chunkMapper).deleteByDocId(DOC_ID);
        verify(fileStorage).removeObject("kb/88/202601/deadbeef.pdf");
        verify(documentMapper).purgeDeleted(DOC_ID);
        verify(countRecalcService).recalcSingle(KB_ID);
    }

    @Test
    @DisplayName("TC-D7-05 过期清理关闭时不做任何 IO")
    void purgeDisabledDoesNothing() {
        properties.setEnabled(false);

        assertThat(service.purgeExpired()).isZero();

        verifyNoInteractions(documentMapper, chunkMapper, vectorDeleteService, fileStorage);
    }

    @Test
    @DisplayName("TC-D7-06 运维摘要：总数/过期数与保留策略取自配置")
    void opsSummaryExposesRetention() {
        when(documentMapper.countAllDeleted()).thenReturn(12L);
        when(documentMapper.countExpired(any(LocalDateTime.class))).thenReturn(4L);

        DocRecycleOpsSummary summary = service.opsSummary();

        assertThat(summary.getTotalDeleted()).isEqualTo(12L);
        assertThat(summary.getExpiredCount()).isEqualTo(4L);
        assertThat(summary.getRetentionDays()).isEqualTo(30);
        assertThat(summary.isPurgeEnabled()).isTrue();
        assertThat(summary.getPurgeCron()).isEqualTo("0 30 4 * * ?");
        assertThat(summary.getGeneratedAt()).isNotNull();
    }

    @Test
    @DisplayName("TC-D7-07 回收站向量补偿成功：按文档清理向量并返回可读结论")
    void compensateVectorSucceeds() {
        when(documentMapper.selectDeletedById(DOC_ID)).thenReturn(deletedDocument());
        KbChunk chunk = new KbChunk();
        chunk.setId(11L);
        chunk.setDocId(DOC_ID);
        when(chunkMapper.selectList(any())).thenReturn(List.of(chunk));
        when(vectorDeleteService.vectorBatchDelete(DOC_ID, KB_ID, List.of(11L))).thenReturn(true);

        DocRecycleCompensationResult result = service.compensateVector(DOC_ID);

        assertThat(result.getDocumentId()).isEqualTo(DOC_ID);
        assertThat(result.getKbId()).isEqualTo(KB_ID);
        assertThat(result.getChunkCount()).isEqualTo(1);
        assertThat(result.isVectorDeleted()).isTrue();
        assertThat(result.getMessage()).contains("向量已清理成功");
        verify(vectorDeleteService).vectorBatchDelete(DOC_ID, KB_ID, List.of(11L));
    }

    @Test
    @DisplayName("TC-D7-08 回收站向量补偿失败：不抛异常，提示已进入死信补偿")
    void compensateVectorFallsBackToDeadLetter() {
        when(documentMapper.selectDeletedById(DOC_ID)).thenReturn(deletedDocument());
        when(chunkMapper.selectList(any())).thenReturn(List.of());
        when(vectorDeleteService.vectorBatchDelete(DOC_ID, KB_ID, List.of())).thenReturn(false);

        DocRecycleCompensationResult result = service.compensateVector(DOC_ID);

        assertThat(result.isVectorDeleted()).isFalse();
        assertThat(result.getMessage()).contains("死信队列");
    }

    @Test
    @DisplayName("TC-D7-09 补偿目标不在回收站：直接拒绝，不触碰 Milvus")
    void compensateVectorRejectsMissingDocument() {
        when(documentMapper.selectDeletedById(DOC_ID)).thenReturn(null);

        assertThatThrownBy(() -> service.compensateVector(DOC_ID))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("回收站中不存在该文档");

        verifyNoInteractions(vectorDeleteService, chunkMapper);
    }

    @Test
    @DisplayName("TC-D7-10 回收站列表按删除时间筛选：条件原样透传给 Mapper")
    void pagePassesDeleteTimeFilters() {
        LocalDateTime deleteStart = LocalDateTime.of(2026, 1, 1, 0, 0);
        LocalDateTime deleteEnd = LocalDateTime.of(2026, 2, 1, 0, 0);
        when(documentMapper.countDeleted(KB_ID, null, null, null, deleteStart, deleteEnd)).thenReturn(1L);
        when(documentMapper.pageDeleted(KB_ID, null, null, null, deleteStart, deleteEnd, 0L, 10L))
                .thenReturn(List.of(deletedDocument()));

        PageResult<DocRecycleItemResponse> page = service.page(KB_ID, null, null, null,
                deleteStart, deleteEnd, 1L, 10L);

        assertThat(page.getTotal()).isEqualTo(1L);
        assertThat(page.getRecords()).hasSize(1);
        verify(documentMapper).pageDeleted(KB_ID, null, null, null, deleteStart, deleteEnd, 0L, 10L);
    }

    private KbDocument deletedDocument() {
        KbDocument document = new KbDocument();
        document.setId(DOC_ID);
        document.setKbId(KB_ID);
        document.setFileName("制度汇编.pdf");
        document.setFileSize(2048L);
        document.setChunkCount(12);
        document.setStatus(KbDocument.STATUS_SUCCESS);
        document.setDeleteTime(LocalDateTime.now().minusDays(40));
        return document;
    }

    private KnowledgeBase knowledgeBase() {
        KnowledgeBase base = new KnowledgeBase();
        base.setId(KB_ID);
        base.setName("制度库");
        return base;
    }
}
