package com.enterprise.kb.document;

import com.enterprise.kb.audit.dto.AuditRecordContext;
import com.enterprise.kb.audit.service.OperationAuditService;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.document.config.DocSnapshotCleanProperties;
import com.enterprise.kb.document.dto.DocSnapshotCleanTask;
import com.enterprise.kb.document.mapper.KbDocSnapshotMapper;
import com.enterprise.kb.document.service.DocSnapshotCleanService;
import com.enterprise.kb.document.service.DocSnapshotPolicyResolver;
import com.enterprise.kb.document.store.DocSnapshotCleanStore;
import com.enterprise.kb.knowledgebase.entity.KnowledgeBase;
import com.enterprise.kb.knowledgebase.mapper.KnowledgeBaseMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P2-22 / P2-23】文档快照清理服务单元测试（Mockito 替身 + 同步执行器）。
 *
 * <p>线程池用"捕获 Runnable 后立即在当前线程执行"的替身，把异步链路变成确定性的同步链路。</p>
 *
 * <p>策略解析使用<b>真实</b>的 {@code DocSnapshotPolicyResolver} + 替身 Mapper，
 * 因此本类同时覆盖 P2-23 的核心行为：按知识库策略执行、跳过关闭快照的知识库、
 * 知识库已删除时回落全局。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P2-22/P2-23：文档快照清理服务")
@org.junit.jupiter.api.Tag("unit")
class DocSnapshotCleanServiceTest {

    /** 测试用知识库ID */
    private static final long KB_ID = 7L;

    private final KbDocSnapshotMapper snapshotMapper = mock(KbDocSnapshotMapper.class);

    private final KnowledgeBaseMapper knowledgeBaseMapper = mock(KnowledgeBaseMapper.class);

    private final DocSnapshotCleanStore cleanStore = mock(DocSnapshotCleanStore.class);

    private final OperationAuditService auditService = mock(OperationAuditService.class);

    private final DocSnapshotCleanProperties properties = properties(true);

    private final DocSnapshotPolicyResolver policyResolver =
            new DocSnapshotPolicyResolver(knowledgeBaseMapper, properties);

    /** 同步执行器：把提交的任务立刻跑掉，便于断言最终状态 */
    private final ThreadPoolTaskExecutor syncExecutor = mock(ThreadPoolTaskExecutor.class);

    /**
     * 纯 Mockito 单测没有 Spring / MyBatis 上下文，{@code LambdaQueryWrapper} 解析列名需要先注册实体的
     * {@code TableInfo}；这里手工初始化一次，保证本类可以脱离 Spring 单独运行。
     */
    @BeforeAll
    static void initMybatisPlusMetadata() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""),
                com.enterprise.kb.document.entity.KbDocSnapshot.class);
    }

    /**
     * 构造被测服务（全局配置：保留 90 天、单文档上限 10、批大小 2、批间不 sleep）。
     *
     * @return 服务实例
     */
    private DocSnapshotCleanService service() {
        doAnswer(invocation -> {
            invocation.getArgument(0, Runnable.class).run();
            return null;
        }).when(syncExecutor).execute(any(Runnable.class));
        when(cleanStore.tryLock(any(Duration.class))).thenReturn(Optional.of("token-1"));
        return new DocSnapshotCleanService(snapshotMapper, cleanStore, properties, auditService,
                new ObjectMapper(), policyResolver, syncExecutor);
    }

    /**
     * 默认配置。
     *
     * @param enabled 是否启用清理任务
     * @return 配置
     */
    private DocSnapshotCleanProperties properties(boolean enabled) {
        DocSnapshotCleanProperties props = new DocSnapshotCleanProperties();
        props.setEnabled(enabled);
        props.setRetainDays(90);
        props.setMaxCountPerDoc(10);
        props.setBatchSize(2);
        props.setBatchSleepMs(0L);
        props.setLockTtl(300_000L);
        return props;
    }

    /**
     * 构造知识库替身。
     *
     * @param enabled    是否开启文档快照
     * @param maxCount   单文档最大快照数（null = 继承全局）
     * @param retainDays 快照保留天数（null = 继承全局）
     * @return 知识库
     */
    private KnowledgeBase kb(boolean enabled, Integer maxCount, Integer retainDays) {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId(KB_ID);
        kb.setSnapshotEnabled(enabled ? 1 : 0);
        kb.setSnapshotMaxCount(maxCount);
        kb.setSnapshotRetainDays(retainDays);
        return kb;
    }

    // ==================================================================
    // TC-C1：过期清理
    // ==================================================================

    @Test
    @DisplayName("TC-C1：过期快照按批删除（批大小 2：两条 + 一条），候选数与删除数写入任务")
    void shouldCleanExpiredInBatches() {
        when(snapshotMapper.selectSnapshotKbIds(0L, 2)).thenReturn(List.of(KB_ID));
        when(knowledgeBaseMapper.selectById(KB_ID)).thenReturn(kb(true, null, null));
        when(snapshotMapper.countExpiredCleanable(eq(KB_ID), any())).thenReturn(3L);
        when(snapshotMapper.countOverLimitExtra(eq(KB_ID), anyInt())).thenReturn(0L);
        when(snapshotMapper.selectExpiredCleanableIds(eq(KB_ID), any(), anyLong(), anyInt()))
                .thenReturn(List.of(10L, 11L), List.of(12L));
        when(snapshotMapper.deleteByIds(any())).thenReturn(2, 1);

        DocSnapshotCleanTask task = service().manualClean();

        assertThat(task.getStatus()).isEqualTo("COMPLETED");
        assertThat(task.getTrigger()).isEqualTo("MANUAL");
        assertThat(task.getCandidateTotal()).isEqualTo(3);
        assertThat(task.getDeletedExpired()).isEqualTo(3);
        assertThat(task.getDeletedOverLimit()).isZero();
        assertThat(task.getDeletedTotal()).isEqualTo(3);
        assertThat(task.getKbScanned()).as("按 1 个知识库的策略执行").isEqualTo(1);
        assertThat(task.getKbSkipped()).isZero();
        assertThat(task.getPolicyScope()).isEqualTo("PER_KB");
        verify(cleanStore).releaseLock("token-1");
    }

    @Test
    @DisplayName("TC-C1：单轮达到删除上限时标记 truncated，剩余留待下一轮")
    void shouldMarkTruncatedWhenCandidatesExceedDeleted() {
        when(snapshotMapper.selectSnapshotKbIds(0L, 2)).thenReturn(List.of(KB_ID));
        when(knowledgeBaseMapper.selectById(KB_ID)).thenReturn(kb(true, null, null));
        when(snapshotMapper.countExpiredCleanable(eq(KB_ID), any())).thenReturn(10L);
        when(snapshotMapper.countOverLimitExtra(eq(KB_ID), anyInt())).thenReturn(5L);
        when(snapshotMapper.selectExpiredCleanableIds(eq(KB_ID), any(), anyLong(), anyInt()))
                .thenReturn(List.of(1L, 2L), List.of());
        when(snapshotMapper.deleteByIds(any())).thenReturn(2);

        DocSnapshotCleanTask task = service().manualClean();

        assertThat(task.getCandidateTotal()).isEqualTo(15);
        assertThat(task.getDeletedTotal()).isEqualTo(2);
        assertThat(task.isTruncated()).isTrue();
        assertThat(task.getMessage()).contains("已达单轮上限");
    }

    // ==================================================================
    // TC-C2：数量超限清理（按知识库上限）
    // ==================================================================

    @Test
    @DisplayName("TC-C2：知识库自定义上限（3）优先于全局（10），保留最新 N 条")
    void shouldCleanOverLimitWithKbMaxCount() {
        when(snapshotMapper.selectSnapshotKbIds(0L, 2)).thenReturn(List.of(KB_ID));
        when(knowledgeBaseMapper.selectById(KB_ID)).thenReturn(kb(true, 3, null));
        when(snapshotMapper.countExpiredCleanable(eq(KB_ID), any())).thenReturn(0L);
        when(snapshotMapper.countOverLimitExtra(eq(KB_ID), eq(3))).thenReturn(2L);
        when(snapshotMapper.selectOverLimitDocIds(eq(KB_ID), eq(3), anyLong(), anyInt()))
                .thenReturn(List.of(100L));
        when(snapshotMapper.selectKeptMinVersion(100L, 3)).thenReturn(5);
        when(snapshotMapper.selectOverLimitIds(100L, 5, 0L, 2))
                .thenReturn(List.of(21L, 22L), List.of());
        when(snapshotMapper.deleteByIds(any())).thenReturn(2);

        DocSnapshotCleanTask task = service().manualClean();

        assertThat(task.getDeletedOverLimit()).isEqualTo(2);
        assertThat(task.getKbCustomized()).as("该库配置了独立上限").isEqualTo(1);
        // 关键：超限判定与保留边界都用知识库上限 3，而不是全局 10
        verify(snapshotMapper).countOverLimitExtra(KB_ID, 3);
        verify(snapshotMapper).selectKeptMinVersion(100L, 3);
    }

    @Test
    @DisplayName("TC-C2：知识库自定义保留天数（7）优先于全局（90）")
    void shouldUseKbRetainDaysForExpiredClean() {
        when(snapshotMapper.selectSnapshotKbIds(0L, 2)).thenReturn(List.of(KB_ID));
        when(knowledgeBaseMapper.selectById(KB_ID)).thenReturn(kb(true, null, 7));
        when(snapshotMapper.countExpiredCleanable(eq(KB_ID), any())).thenReturn(1L);
        when(snapshotMapper.countOverLimitExtra(eq(KB_ID), anyInt())).thenReturn(0L);
        when(snapshotMapper.selectExpiredCleanableIds(eq(KB_ID), any(), anyLong(), anyInt()))
                .thenReturn(List.of(9L));
        when(snapshotMapper.deleteByIds(any())).thenReturn(1);

        DocSnapshotCleanTask task = service().manualClean();

        assertThat(task.getDeletedExpired()).isEqualTo(1);
        assertThat(task.getKbCustomized()).isEqualTo(1);
        // 保留 7 天 → 时间上界应远晚于"全局 90 天"的边界
        ArgumentCaptor<LocalDateTime> captor = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(snapshotMapper).countExpiredCleanable(eq(KB_ID), captor.capture());
        assertThat(captor.getValue()).isAfter(LocalDateTime.now().minusDays(30));
    }

    @Test
    @DisplayName("TC-C2：某文档快照数未超过上限时（边界为 null）不删除任何行")
    void shouldSkipDocumentWithoutBoundary() {
        when(snapshotMapper.selectSnapshotKbIds(0L, 2)).thenReturn(List.of(KB_ID));
        when(knowledgeBaseMapper.selectById(KB_ID)).thenReturn(kb(true, null, null));
        when(snapshotMapper.countExpiredCleanable(eq(KB_ID), any())).thenReturn(0L);
        when(snapshotMapper.countOverLimitExtra(eq(KB_ID), anyInt())).thenReturn(0L);
        when(snapshotMapper.selectOverLimitDocIds(eq(KB_ID), anyInt(), anyLong(), anyInt()))
                .thenReturn(List.of(200L));
        when(snapshotMapper.selectKeptMinVersion(200L, 10)).thenReturn(null);

        DocSnapshotCleanTask task = service().manualClean();

        assertThat(task.getDeletedTotal()).isZero();
        verify(snapshotMapper, never()).deleteByIds(any());
    }

    // ==================================================================
    // TC-C3：知识库开关 / 全局禁用 / 锁冲突
    // ==================================================================

    @Test
    @DisplayName("TC-C3：关闭文档快照的知识库整体跳过清理，其余知识库照常执行")
    void shouldSkipDisabledKnowledgeBase() {
        long disabledKb = 8L;
        when(snapshotMapper.selectSnapshotKbIds(0L, 2)).thenReturn(List.of(KB_ID, disabledKb));
        when(knowledgeBaseMapper.selectById(KB_ID)).thenReturn(kb(true, null, null));
        KnowledgeBase disabled = kb(false, null, null);
        disabled.setId(disabledKb);
        when(knowledgeBaseMapper.selectById(disabledKb)).thenReturn(disabled);
        when(snapshotMapper.countExpiredCleanable(eq(KB_ID), any())).thenReturn(1L);
        when(snapshotMapper.countOverLimitExtra(eq(KB_ID), anyInt())).thenReturn(0L);
        when(snapshotMapper.selectExpiredCleanableIds(eq(KB_ID), any(), anyLong(), anyInt()))
                .thenReturn(List.of(5L));
        when(snapshotMapper.deleteByIds(any())).thenReturn(1);

        DocSnapshotCleanTask task = service().manualClean();

        assertThat(task.getKbScanned()).as("只按开启快照的库执行").isEqualTo(1);
        assertThat(task.getKbSkipped()).as("关闭快照的库被跳过").isEqualTo(1);
        assertThat(task.getDeletedExpired()).isEqualTo(1);
        // 关闭的库连候选统计都不应该发生
        verify(snapshotMapper, never()).countExpiredCleanable(eq(disabledKb), any());
        verify(snapshotMapper, never()).selectExpiredCleanableIds(eq(disabledKb), any(), anyLong(), anyInt());
    }

    @Test
    @DisplayName("TC-C3：知识库已被删除（查不到 KB 行）时回落全局策略，历史快照不会被漏掉")
    void shouldFallbackToGlobalForMissingKnowledgeBase() {
        when(snapshotMapper.selectSnapshotKbIds(0L, 2)).thenReturn(List.of(999L));
        when(knowledgeBaseMapper.selectById(999L)).thenReturn(null);
        when(snapshotMapper.countExpiredCleanable(eq(999L), any())).thenReturn(1L);
        when(snapshotMapper.countOverLimitExtra(eq(999L), anyInt())).thenReturn(0L);
        when(snapshotMapper.selectExpiredCleanableIds(eq(999L), any(), anyLong(), anyInt()))
                .thenReturn(List.of(7L));
        when(snapshotMapper.deleteByIds(any())).thenReturn(1);

        DocSnapshotCleanTask task = service().manualClean();

        assertThat(task.getDeletedExpired()).isEqualTo(1);
        assertThat(task.getKbCustomized()).isZero();
        verify(snapshotMapper).countOverLimitExtra(999L, 10);
    }

    @Test
    @DisplayName("TC-C3：总开关关闭时手动触发被拒绝，定时任务直接跳过")
    void shouldRejectWhenDisabled() {
        DocSnapshotCleanService service = new DocSnapshotCleanService(snapshotMapper, cleanStore,
                properties(false), auditService, new ObjectMapper(), policyResolver, syncExecutor);

        DocSnapshotCleanTask task = service.manualClean();
        assertThat(task.getStatus()).isEqualTo("REJECTED");
        assertThat(task.getMessage()).contains("已关闭");
        verify(snapshotMapper, never()).selectSnapshotKbIds(anyLong(), anyInt());
        verify(syncExecutor, never()).execute(any(Runnable.class));

        service.scheduledClean();
        verify(cleanStore, never()).tryLock(any(Duration.class));
    }

    @Test
    @DisplayName("TC-C3：分布式锁被其它实例占用时不执行清理")
    void shouldRejectWhenLockOccupied() {
        DocSnapshotCleanService service = service();
        when(cleanStore.tryLock(any(Duration.class))).thenReturn(Optional.empty());

        DocSnapshotCleanTask task = service.manualClean();

        assertThat(task.getStatus()).isEqualTo("REJECTED");
        assertThat(task.getMessage()).contains("分布式锁被占用");
        verify(syncExecutor, never()).execute(any(Runnable.class));
        verify(auditService, never()).recordNow(any());
    }

    // ==================================================================
    // TC-C4：手动任务与进度查询
    // ==================================================================

    @Test
    @DisplayName("TC-C4：手动任务返回 taskId，异步线程未跑完时状态为 RUNNING，可凭 taskId 查询")
    void shouldReturnRunningTaskForManualTrigger() {
        AtomicReference<Runnable> captured = new AtomicReference<>();
        ThreadPoolTaskExecutor asyncExecutor = mock(ThreadPoolTaskExecutor.class);
        doAnswer(invocation -> {
            captured.set(invocation.getArgument(0, Runnable.class));
            return null;
        }).when(asyncExecutor).execute(any(Runnable.class));
        when(cleanStore.tryLock(any(Duration.class))).thenReturn(Optional.of("token-2"));
        DocSnapshotCleanService service = new DocSnapshotCleanService(snapshotMapper, cleanStore,
                properties, auditService, new ObjectMapper(), policyResolver, asyncExecutor);

        DocSnapshotCleanTask task = service.manualClean();

        assertThat(task.getTaskId()).isNotBlank();
        assertThat(task.getStatus()).isEqualTo("RUNNING");
        assertThat(task.isRunning()).isTrue();
        assertThat(service.getTask(task.getTaskId()).getTaskId()).isEqualTo(task.getTaskId());
        verify(cleanStore, times(1)).save(any(DocSnapshotCleanTask.class));

        captured.get().run();
        assertThat(service.getTask(task.getTaskId()).getStatus()).isEqualTo("COMPLETED");
    }

    @Test
    @DisplayName("TC-C4：已有任务运行中时重复触发被拒绝（幂等）")
    void shouldRejectConcurrentManualTrigger() {
        AtomicReference<Runnable> captured = new AtomicReference<>();
        ThreadPoolTaskExecutor asyncExecutor = mock(ThreadPoolTaskExecutor.class);
        doAnswer(invocation -> {
            captured.set(invocation.getArgument(0, Runnable.class));
            return null;
        }).when(asyncExecutor).execute(any(Runnable.class));
        when(cleanStore.tryLock(any(Duration.class))).thenReturn(Optional.of("token-3"));
        DocSnapshotCleanService service = new DocSnapshotCleanService(snapshotMapper, cleanStore,
                properties, auditService, new ObjectMapper(), policyResolver, asyncExecutor);

        service.manualClean();
        DocSnapshotCleanTask second = service.manualClean();

        assertThat(second.getStatus()).isEqualTo("REJECTED");
        assertThat(second.getMessage()).contains("已有清理任务运行中");
    }

    @Test
    @DisplayName("TC-C4：taskId 不存在或已过期 → 30015")
    void shouldFailWhenTaskNotFound() {
        when(cleanStore.find("missing")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service().getTask("missing"))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.DOC_SNAPSHOT_CLEAN_TASK_NOT_FOUND.getCode());
    }

    // ==================================================================
    // TC-C5：审计日志（含知识库策略标识）
    // ==================================================================

    @Test
    @DisplayName("TC-C5：清理结束写审计（触发方式、清理条数、结果、知识库策略标识）")
    void shouldWriteAuditAfterClean() throws Exception {
        when(snapshotMapper.selectSnapshotKbIds(0L, 2)).thenReturn(List.of(KB_ID));
        when(knowledgeBaseMapper.selectById(KB_ID)).thenReturn(kb(true, 3, null));
        when(snapshotMapper.countExpiredCleanable(eq(KB_ID), any())).thenReturn(1L);
        when(snapshotMapper.countOverLimitExtra(eq(KB_ID), anyInt())).thenReturn(0L);
        when(snapshotMapper.selectExpiredCleanableIds(eq(KB_ID), any(), anyLong(), anyInt()))
                .thenReturn(List.of(9L));
        when(snapshotMapper.deleteByIds(any())).thenReturn(1);

        service().manualClean();

        ArgumentCaptor<AuditRecordContext> captor = ArgumentCaptor.forClass(AuditRecordContext.class);
        verify(auditService).recordNow(captor.capture());
        AuditRecordContext context = captor.getValue();
        assertThat(context.getModule()).isEqualTo("DOCUMENT");
        assertThat(context.getAction()).isEqualTo("SNAPSHOT_CLEAN");
        assertThat(context.getResult()).isEqualTo("SUCCESS");
        assertThat(context.getBeforeSnapshot()).contains("MANUAL").contains("PER_KB");
        assertThat(context.getAfterSnapshot())
                .contains("\"deletedTotal\":1")
                .contains("\"kbScanned\":1")
                .contains("\"kbSkipped\":0")
                .contains("\"kbCustomized\":1")
                .contains("COMPLETED");
    }

    // ==================================================================
    // TC-C6：异常终止
    // ==================================================================

    @Test
    @DisplayName("TC-C6：清理过程异常立即终止，状态 FAILED、锁释放、审计标记失败、已删除不回滚")
    void shouldFailFastOnException() {
        when(snapshotMapper.selectSnapshotKbIds(anyLong(), anyInt()))
                .thenThrow(new IllegalStateException("数据库不可用"));

        DocSnapshotCleanTask task = service().manualClean();

        assertThat(task.getStatus()).isEqualTo("FAILED");
        assertThat(task.getMessage()).contains("异常终止").contains("数据库不可用");
        verify(cleanStore).releaseLock("token-1");
        ArgumentCaptor<AuditRecordContext> captor = ArgumentCaptor.forClass(AuditRecordContext.class);
        verify(auditService).recordNow(captor.capture());
        assertThat(captor.getValue().getResult()).isEqualTo("FAIL");
        assertThat(captor.getValue().getErrorMsg()).contains("数据库不可用");
    }
}
