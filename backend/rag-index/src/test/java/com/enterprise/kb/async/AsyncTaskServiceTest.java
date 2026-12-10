package com.enterprise.kb.async;

import com.enterprise.kb.async.config.AsyncTaskProperties;
import com.enterprise.kb.async.constant.AsyncTaskStatus;
import com.enterprise.kb.async.constant.AsyncTaskType;
import com.enterprise.kb.async.entity.KbAsyncTask;
import com.enterprise.kb.async.mapper.KbAsyncTaskMapper;
import com.enterprise.kb.async.service.AsyncTaskService;
import com.enterprise.kb.async.store.AsyncTaskLockStore;
import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.security.LoginUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P2-26】异步任务中心服务单元测试。
 *
 * <p>覆盖：任务创建（含创建人/过期时间/类型）、状态流转、进度百分比计算、
 * <b>取消幂等性</b>与终态拒绝、已取消任务不被终态覆盖、过期清理（含锁与分批）、执行锁。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P2-26：异步任务中心服务")
@org.junit.jupiter.api.Tag("unit")
class AsyncTaskServiceTest {

    private final KbAsyncTaskMapper taskMapper = mock(KbAsyncTaskMapper.class);

    private final AsyncTaskLockStore lockStore = mock(AsyncTaskLockStore.class);

    private final AsyncTaskProperties properties = new AsyncTaskProperties();

    /** 【P2-28】查询任务时的数据权限校验 */
    private final com.enterprise.kb.knowledgebase.service.KbMembershipService kbMembershipService =
            mock(com.enterprise.kb.knowledgebase.service.KbMembershipService.class);

    /** 【P2-27】失败告警的通知入口（本测试只关心被调用，不关心其内部行为） */
    private final com.enterprise.kb.async.service.AsyncMessageService messageService =
            mock(com.enterprise.kb.async.service.AsyncMessageService.class);

    private AsyncTaskService service;

    @BeforeEach
    void setUp() {
        properties.setExpireDays(30);
        properties.setCleanBatchSize(2);
        service = new AsyncTaskService(taskMapper, lockStore, properties, new ObjectMapper(), messageService,
                kbMembershipService);
        LoginUser loginUser = new LoginUser(1L, "admin", null, "管理员", 1, Set.of("ROLE_ADMIN"), Set.of());
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(loginUser, null, loginUser.getAuthorities()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    /**
     * 构造任务实体。
     *
     * @param status    状态
     * @param total     总数
     * @param processed 已完成
     * @return 任务
     */
    private KbAsyncTask task(String status, int total, int processed) {
        KbAsyncTask task = new KbAsyncTask();
        task.setTaskId("t-1");
        task.setTaskType(AsyncTaskType.DOC_BATCH_RESTORE);
        task.setKbId(7L);
        task.setStatus(status);
        task.setTotalCount(total);
        task.setProcessedCount(processed);
        task.setFailedCount(0);
        task.setProgressPercent(0);
        task.setCreateBy("admin");
        task.setCreateTime(LocalDateTime.now().minusDays(1));
        return task;
    }

    // ==================================================================
    // TC-A1：创建
    // ==================================================================

    @Test
    @DisplayName("TC-A1：创建任务写入 PENDING、创建人、32 位任务ID、doc_ids JSON 与过期时间（+30 天）")
    void shouldCreateTask() {
        service.create(AsyncTaskType.DOC_BATCH_PURGE, 7L, List.of(101L, 102L, 103L), 3);

        ArgumentCaptor<KbAsyncTask> captor = ArgumentCaptor.forClass(KbAsyncTask.class);
        verify(taskMapper).insert(captor.capture());
        KbAsyncTask saved = captor.getValue();

        assertThat(saved.getTaskId()).hasSize(32);
        assertThat(saved.getTaskType()).isEqualTo(AsyncTaskType.DOC_BATCH_PURGE);
        assertThat(saved.getStatus()).isEqualTo(AsyncTaskStatus.PENDING);
        assertThat(saved.getKbId()).isEqualTo(7L);
        assertThat(saved.getTotalCount()).isEqualTo(3);
        assertThat(saved.getProcessedCount()).isZero();
        assertThat(saved.getFailedCount()).isZero();
        assertThat(saved.getProgressPercent()).isZero();
        assertThat(saved.getCreateBy()).isEqualTo("admin");
        assertThat(saved.getDocIds()).isEqualTo("[101,102,103]");
        assertThat(saved.getEndTime()).isNull();
        assertThat(saved.getExpireTime()).isAfter(LocalDateTime.now().plusDays(29));
    }

    @Test
    @DisplayName("TC-A1：保留天数配置为 0 时按 1 天生效（防呆，避免把正在跑的任务清掉）")
    void shouldClampExpireDays() {
        properties.setExpireDays(0);
        assertThat(properties.effectiveExpireDays()).isEqualTo(1);
    }

    // ==================================================================
    // TC-A2：进度与状态流转
    // ==================================================================

    @Test
    @DisplayName("TC-A2：进度上报按百分比计算并透传失败数（10 条完成 3 条 → 30%）")
    void shouldReportProgressWithPercent() {
        when(taskMapper.selectById("t-1")).thenReturn(task(AsyncTaskStatus.RUNNING, 10, 0));
        when(taskMapper.updateProgress(anyString(), anyInt(), anyInt(), anyInt())).thenReturn(1);

        assertThat(service.reportProgress("t-1", 3, 1)).isTrue();

        verify(taskMapper).updateProgress("t-1", 3, 1, 30);
    }

    @Test
    @DisplayName("TC-A2：总数为 0 的任务进度按 100% 处理；已终态任务不再被进度覆盖")
    void shouldHandleZeroTotalAndTerminalTask() {
        when(taskMapper.selectById("t-1")).thenReturn(task(AsyncTaskStatus.RUNNING, 0, 0));
        when(taskMapper.updateProgress(anyString(), anyInt(), anyInt(), anyInt())).thenReturn(1);
        service.reportProgress("t-1", 0, 0);
        verify(taskMapper).updateProgress("t-1", 0, 0, 100);

        // 数据库层的状态守卫：终态任务更新影响行数为 0 → 服务返回 false
        when(taskMapper.updateProgress(anyString(), anyInt(), anyInt(), anyInt())).thenReturn(0);
        assertThat(service.reportProgress("t-1", 5, 0)).isFalse();
    }

    @Test
    @DisplayName("TC-A2：有失败条目 → FAILED（摘要留存）；全部成功 → SUCCESS")
    void shouldFinishWithStatusByFailure() {
        when(taskMapper.selectById("t-1")).thenReturn(task(AsyncTaskStatus.RUNNING, 4, 4));
        when(taskMapper.finish(anyString(), anyString(), anyInt(), anyInt(), anyInt(), any(), any())).thenReturn(1);

        assertThat(service.markFinished("t-1", 4, 1, "1 条恢复失败")).isTrue();
        verify(taskMapper).finish(eq("t-1"), eq(AsyncTaskStatus.FAILED), eq(4), eq(1), eq(100),
                eq("1 条恢复失败"), any(LocalDateTime.class));

        assertThat(service.markFinished("t-1", 4, 0, "全部成功")).isTrue();
        verify(taskMapper).finish(eq("t-1"), eq(AsyncTaskStatus.SUCCESS), eq(4), eq(0), eq(100),
                eq("全部成功"), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("TC-A2：异常失败写入异常摘要（类名+消息+首帧，超长截断）")
    void shouldMarkFailedWithSummary() {
        when(taskMapper.selectById("t-1")).thenReturn(task(AsyncTaskStatus.RUNNING, 4, 2));
        when(taskMapper.finish(anyString(), anyString(), anyInt(), anyInt(), anyInt(), any(), any())).thenReturn(1);

        service.markFailed("t-1", 2, 1, new IllegalStateException("数据库连接超时"));

        ArgumentCaptor<String> summary = ArgumentCaptor.forClass(String.class);
        verify(taskMapper).finish(eq("t-1"), eq(AsyncTaskStatus.FAILED), eq(2), eq(1), eq(50),
                summary.capture(), any(LocalDateTime.class));
        assertThat(summary.getValue()).contains("IllegalStateException").contains("数据库连接超时");
    }

    @Test
    @DisplayName("TC-A2：任务不存在时进度/终态更新安全返回 false（不抛异常）")
    void shouldReturnFalseWhenTaskMissing() {
        when(taskMapper.selectById("absent")).thenReturn(null);
        assertThat(service.reportProgress("absent", 1, 0)).isFalse();
        assertThat(service.markFinished("absent", 1, 0, "x")).isFalse();
    }

    // ==================================================================
    // TC-A3：取消
    // ==================================================================

    @Test
    @DisplayName("TC-A3：取消运行中任务 → CANCELLED；重复取消幂等（不再执行 UPDATE、不报错）")
    void shouldCancelIdempotently() {
        when(taskMapper.selectById("t-1")).thenReturn(task(AsyncTaskStatus.RUNNING, 5, 1));
        when(taskMapper.cancel(eq("t-1"), any(LocalDateTime.class))).thenReturn(1);
        KbAsyncTask cancelled = task(AsyncTaskStatus.CANCELLED, 5, 1);
        when(taskMapper.selectById("t-1")).thenReturn(task(AsyncTaskStatus.RUNNING, 5, 1), cancelled);

        KbAsyncTask first = service.cancel("t-1");
        assertThat(first.getStatus()).isEqualTo(AsyncTaskStatus.CANCELLED);
        verify(taskMapper, times(1)).cancel(eq("t-1"), any(LocalDateTime.class));

        // 第二次取消：已经是 CANCELLED → 幂等返回，不再触发 UPDATE
        KbAsyncTask second = service.cancel("t-1");
        assertThat(second.getStatus()).isEqualTo(AsyncTaskStatus.CANCELLED);
        verify(taskMapper, times(1)).cancel(eq("t-1"), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("TC-A3：已成功/已失败的任务拒绝取消（避免「看起来取消了其实早跑完」）")
    void shouldRejectCancelOnTerminalTask() {
        when(taskMapper.selectById("t-1")).thenReturn(task(AsyncTaskStatus.SUCCESS, 5, 5));
        assertThatThrownBy(() -> service.cancel("t-1"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("无法取消");

        when(taskMapper.selectById("t-2")).thenReturn(task(AsyncTaskStatus.FAILED, 5, 5));
        assertThatThrownBy(() -> service.cancel("t-2"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("无法取消");
        verify(taskMapper, never()).cancel(anyString(), any());
    }

    @Test
    @DisplayName("TC-A3：任务不存在时取消 → 30016")
    void shouldRejectCancelMissingTask() {
        when(taskMapper.selectById("absent")).thenReturn(null);
        assertThatThrownBy(() -> service.cancel("absent"))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.ASYNC_TASK_NOT_FOUND.getCode());
    }

    @Test
    @DisplayName("TC-A3：已取消的任务不会被后续「成功/失败」覆盖（保持取消语义）")
    void shouldKeepCancelledStatus() {
        when(taskMapper.selectById("t-1")).thenReturn(task(AsyncTaskStatus.CANCELLED, 5, 2));
        assertThat(service.markFinished("t-1", 5, 0, "跑完了")).isFalse();
        verify(taskMapper, never()).finish(anyString(), anyString(), anyInt(), anyInt(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("TC-A3：isCancelled 在任务不存在时返回 true（执行方据此安全退出）")
    void shouldTreatMissingTaskAsCancelled() {
        when(taskMapper.selectById("t-1")).thenReturn(task(AsyncTaskStatus.RUNNING, 1, 0));
        assertThat(service.isCancelled("t-1")).isFalse();
        when(taskMapper.selectById("gone")).thenReturn(null);
        assertThat(service.isCancelled("gone")).isTrue();
    }

    // ==================================================================
    // TC-A4：过期清理与执行锁
    // ==================================================================

    @Test
    @DisplayName("TC-A4：过期清理分批删除（单批未满即停止），未抢到锁返回 0")
    void shouldCleanExpiredInBatches() {
        when(lockStore.tryLockClean(any(Duration.class))).thenReturn(Optional.of("token"));
        when(taskMapper.deleteExpired(any(LocalDateTime.class), eq(2))).thenReturn(2, 1);

        int deleted = service.cleanExpired();

        assertThat(deleted).isEqualTo(3);
        verify(taskMapper, times(2)).deleteExpired(any(LocalDateTime.class), eq(2));
        verify(lockStore).releaseCleanLock("token");

        // 未抢到锁：直接返回 0，且不执行删除
        when(lockStore.tryLockClean(any(Duration.class))).thenReturn(Optional.empty());
        assertThat(service.cleanExpired()).isZero();
    }

    @Test
    @DisplayName("TC-A4：清理关闭时不执行（cleanEnabled=false）")
    void shouldSkipCleanWhenDisabled() {
        properties.setCleanEnabled(false);
        service.scheduledCleanExpired();
        verify(taskMapper, never()).deleteExpired(any(), anyInt());
    }

    @Test
    @DisplayName("TC-A4：执行锁被占用时 startRun 返回空（同一任务不重复执行），持锁后置 RUNNING")
    void shouldGuardDuplicateRun() {
        when(lockStore.tryLockRun(eq("t-1"), any(Duration.class))).thenReturn(Optional.empty());
        assertThat(service.startRun("t-1")).isEmpty();
        verify(taskMapper, never()).updateProgress(anyString(), anyInt(), anyInt(), anyInt());

        when(lockStore.tryLockRun(eq("t-1"), any(Duration.class))).thenReturn(Optional.of("token-1"));
        when(taskMapper.selectById("t-1")).thenReturn(task(AsyncTaskStatus.PENDING, 5, 0));
        assertThat(service.startRun("t-1")).contains("token-1");
        verify(taskMapper).updateProgress("t-1", 0, 0, 0);
    }

    @Test
    @DisplayName("TC-A4：分页查询参数校验（非法类型/状态直接拒绝）")
    void shouldValidateQueryParams() {
        assertThatThrownBy(() -> service.page("NOT_A_TYPE", null, null, null, null, null, 1, 10))
                .isInstanceOf(BusinessException.class).hasMessageContaining("不支持的任务类型");
        assertThatThrownBy(() -> service.page(null, "NOT_A_STATUS", null, null, null, null, 1, 10))
                .isInstanceOf(BusinessException.class).hasMessageContaining("不支持的任务状态");

        // 【P2-28】分页查询新增两个参数：管理员视角标记 + 可见知识库ID列表
        when(taskMapper.countTasks(any(), any(), any(), any(), any(), any(), anyBoolean(), any())).thenReturn(1L);
        when(taskMapper.pageTasks(any(), any(), any(), any(), any(), any(), anyBoolean(), any(), anyLong(), anyLong()))
                .thenReturn(List.of(task(AsyncTaskStatus.SUCCESS, 1, 1)));
        PageResult<com.enterprise.kb.async.dto.AsyncTaskResponse> page =
                service.page(AsyncTaskType.DOC_BATCH_RESTORE, AsyncTaskStatus.SUCCESS, "admin", null, null, null, 1, 10);
        assertThat(page.getTotal()).isEqualTo(1);
        assertThat(page.getRecords()).hasSize(1);
        assertThat(page.getRecords().get(0).getTaskTypeName()).isEqualTo("文档批量恢复");
    }
}
