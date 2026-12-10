package com.enterprise.kb.async;

import com.enterprise.kb.async.config.AsyncTaskProperties;
import com.enterprise.kb.async.constant.AsyncTaskResourceType;
import com.enterprise.kb.async.constant.AsyncTaskStatus;
import com.enterprise.kb.async.constant.AsyncTaskType;
import com.enterprise.kb.async.dto.AsyncTaskDetailResponse;
import com.enterprise.kb.async.entity.KbAsyncTask;
import com.enterprise.kb.async.mapper.KbAsyncTaskMapper;
import com.enterprise.kb.async.service.AsyncMessageService;
import com.enterprise.kb.async.service.AsyncTaskService;
import com.enterprise.kb.async.store.AsyncTaskLockStore;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.security.LoginUser;
import com.enterprise.kb.knowledgebase.service.KbMembershipService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 【P2-28】异步任务资源绑定与查询期数据权限单元测试。
 *
 * <p>覆盖：创建时绑定资源（含 startRun 统一封装与非法类型归一化）、
 * 任务详情可见性（绑定知识库/文档/向量死信、全局任务仅管理员）、越权返回 30018。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P2-28：异步任务资源绑定与数据权限")
@org.junit.jupiter.api.Tag("unit")
class AsyncTaskResourcePermissionTest {

    private static final Long KB_ID = 7L;

    private final KbAsyncTaskMapper taskMapper = mock(KbAsyncTaskMapper.class);

    private final AsyncTaskLockStore lockStore = mock(AsyncTaskLockStore.class);

    private final AsyncTaskProperties properties = new AsyncTaskProperties();

    private final AsyncMessageService messageService = mock(AsyncMessageService.class);

    private final KbMembershipService kbMembershipService = mock(KbMembershipService.class);

    private AsyncTaskService service;

    @BeforeEach
    void setUp() {
        service = new AsyncTaskService(taskMapper, lockStore, properties, new ObjectMapper(),
                messageService, kbMembershipService);
        login("admin", 1L, "ROLE_ADMIN");
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    /**
     * 放入登录态。
     *
     * @param username  用户名
     * @param userId    用户ID
     * @param roleCodes 角色编码
     */
    private void login(String username, Long userId, String... roleCodes) {
        LoginUser loginUser = new LoginUser(userId, username, null, username, 1,
                Set.of(roleCodes), Set.of());
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(loginUser, null, loginUser.getAuthorities()));
    }

    /**
     * 构造任务实体。
     *
     * @param resourceType 资源类型
     * @param resourceId   资源ID
     * @param kbId         知识库ID
     * @return 任务
     */
    private KbAsyncTask task(String resourceType, Long resourceId, Long kbId) {
        KbAsyncTask task = new KbAsyncTask();
        task.setTaskId("t-1");
        task.setTaskType(AsyncTaskType.DOC_BATCH_RESTORE);
        task.setStatus(AsyncTaskStatus.RUNNING);
        task.setResourceType(resourceType);
        task.setResourceId(resourceId);
        task.setKbId(kbId);
        task.setTotalCount(2);
        task.setProcessedCount(0);
        task.setFailedCount(0);
        task.setProgressPercent(0);
        task.setCreateBy("admin");
        return task;
    }

    // ==================================================================
    // TC-R1：创建时绑定资源
    // ==================================================================

    @Test
    @DisplayName("TC-R1：创建任务时写入绑定的资源类型/资源ID；不传资源的重载视为全局任务")
    void shouldBindResourceOnCreate() {
        service.create(AsyncTaskType.DOC_BATCH_RESTORE, AsyncTaskResourceType.KB, KB_ID, KB_ID,
                List.of(101L), 1);

        ArgumentCaptor<KbAsyncTask> captor = ArgumentCaptor.forClass(KbAsyncTask.class);
        org.mockito.Mockito.verify(taskMapper).insert(captor.capture());
        assertThat(captor.getValue().getResourceType()).isEqualTo(AsyncTaskResourceType.KB);
        assertThat(captor.getValue().getResourceId()).isEqualTo(KB_ID);

        service.create(AsyncTaskType.KB_COUNT_RECALC, null, null, null, null, 5);
        ArgumentCaptor<KbAsyncTask> globalCaptor = ArgumentCaptor.forClass(KbAsyncTask.class);
        org.mockito.Mockito.verify(taskMapper, org.mockito.Mockito.times(2)).insert(globalCaptor.capture());
        KbAsyncTask global = globalCaptor.getAllValues().get(1);
        assertThat(global.getResourceType()).isNull();
        assertThat(global.getResourceId()).isNull();
    }

    @Test
    @DisplayName("TC-R1：非法资源类型 / 只有类型没有ID → 归一化为全局任务（不会写进无法判权的脏值）")
    void shouldNormalizeInvalidResource() {
        service.create(AsyncTaskType.DOC_BATCH_PURGE, "NOT_A_TYPE", KB_ID, KB_ID, null, 1);
        service.create(AsyncTaskType.DOC_BATCH_PURGE, AsyncTaskResourceType.KB, null, null, null, 1);

        ArgumentCaptor<KbAsyncTask> captor = ArgumentCaptor.forClass(KbAsyncTask.class);
        org.mockito.Mockito.verify(taskMapper, org.mockito.Mockito.times(2)).insert(captor.capture());
        assertThat(captor.getAllValues()).allSatisfy(task -> {
            assertThat(task.getResourceType()).isNull();
            assertThat(task.getResourceId()).isNull();
        });
    }

    @Test
    @DisplayName("TC-R1：startRun 统一封装——创建 + 绑定资源 + 抢执行锁并置 RUNNING")
    void shouldStartRunWithResource() {
        when(taskMapper.selectById(any())).thenAnswer(invocation -> task(
                AsyncTaskResourceType.KB, KB_ID, KB_ID));
        when(taskMapper.updateProgress(any(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(1);
        when(lockStore.tryLockRun(any(), any(Duration.class))).thenReturn(Optional.of("token-1"));

        AsyncTaskService.AsyncTaskHandle handle = service.startRun(AsyncTaskType.DOC_BATCH_RESTORE,
                AsyncTaskResourceType.DOC, 101L, KB_ID, List.of(101L), 1);

        assertThat(handle.taskId()).hasSize(32);
        assertThat(handle.locked()).isTrue();
        assertThat(handle.lockToken()).isEqualTo("token-1");
        ArgumentCaptor<KbAsyncTask> captor = ArgumentCaptor.forClass(KbAsyncTask.class);
        org.mockito.Mockito.verify(taskMapper).insert(captor.capture());
        assertThat(captor.getValue().getResourceType()).isEqualTo(AsyncTaskResourceType.DOC);
        assertThat(captor.getValue().getResourceId()).isEqualTo(101L);
        assertThat(captor.getValue().getKbId()).isEqualTo(KB_ID);
    }

    // ==================================================================
    // TC-R2：查询期数据权限
    // ==================================================================

    @Test
    @DisplayName("TC-R2：管理员可查看全部任务（含全局任务与历史无绑定任务）")
    void shouldAllowAdminForEverything() {
        assertThat(service.canView(task(AsyncTaskResourceType.KB, 999L, 999L))).isTrue();
        assertThat(service.canView(task(null, null, null))).isTrue();
    }

    @Test
    @DisplayName("TC-R2：非管理员——绑定知识库时按库判权；无权限返回 false（随后 30018）")
    void shouldCheckKbPermissionForNonAdmin() {
        login("kbmgr", 3L, "ROLE_KB_MANAGER");
        when(taskMapper.selectById("t-1")).thenReturn(task(AsyncTaskResourceType.KB, KB_ID, KB_ID));

        when(kbMembershipService.canRead(3L, KB_ID)).thenReturn(false);
        assertThat(service.canView(task(AsyncTaskResourceType.KB, KB_ID, KB_ID))).isFalse();
        assertThatThrownBy(() -> service.detail("t-1"))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.ASYNC_TASK_ACCESS_DENIED.getCode());

        when(kbMembershipService.canRead(3L, KB_ID)).thenReturn(true);
        AsyncTaskDetailResponse detail = service.detail("t-1");
        assertThat(detail.getTaskId()).isEqualTo("t-1");
        assertThat(detail.getResourceType()).isEqualTo(AsyncTaskResourceType.KB);
        assertThat(detail.getResourceId()).isEqualTo(KB_ID);
    }

    @Test
    @DisplayName("TC-R2：文档类任务按任务上的 kbId 判权；跨库（kbId 为空）与非管理员全局任务一律不可见")
    void shouldCheckDocResourceByKbId() {
        login("kbmgr", 3L, "ROLE_KB_MANAGER");
        when(kbMembershipService.canRead(3L, KB_ID)).thenReturn(true);

        assertThat(service.canView(task(AsyncTaskResourceType.DOC, 101L, KB_ID))).isTrue();
        // 跨库批量（kbId 为空）：无法判权 → 归为全局任务，仅管理员可见
        assertThat(service.canView(task(AsyncTaskResourceType.DOC, 101L, null))).isFalse();
        // 全局任务（含 P2-26/P2-27 历史任务）
        assertThat(service.canView(task(null, null, null))).isFalse();
        // 向量死信按 kbId（resource_id）判权
        when(kbMembershipService.canRead(3L, 555L)).thenReturn(false);
        assertThat(service.canView(task(AsyncTaskResourceType.VECTOR_DL, 555L, 555L))).isFalse();
    }

    @Test
    @DisplayName("TC-R2：取消任务同样受数据权限约束（知识库管理员不能取消别的库的任务）")
    void shouldGuardCancelByResource() {
        login("kbmgr", 3L, "ROLE_KB_MANAGER");
        when(taskMapper.selectById("t-1")).thenReturn(task(AsyncTaskResourceType.KB, KB_ID, KB_ID));
        when(kbMembershipService.canRead(3L, KB_ID)).thenReturn(false);

        assertThatThrownBy(() -> service.cancel("t-1"))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.ASYNC_TASK_ACCESS_DENIED.getCode());
        org.mockito.Mockito.verify(taskMapper, org.mockito.Mockito.never())
                .cancel(any(), any(java.time.LocalDateTime.class));
    }

    @Test
    @DisplayName("TC-R2：列表过滤——管理员不过滤资源；非管理员按可见知识库过滤；无可见库直接返回空页")
    void shouldFilterListByAccessibleKbIds() {
        when(taskMapper.countTasks(any(), any(), any(), any(), any(), any(), eq(true), any())).thenReturn(3L);
        when(taskMapper.pageTasks(any(), any(), any(), any(), any(), any(), eq(true), any(), anyLong(), anyLong()))
                .thenReturn(List.of(task(AsyncTaskResourceType.KB, KB_ID, KB_ID)));
        assertThat(service.page(null, null, null, null, null, null, 1, 10).getTotal()).isEqualTo(3L);

        login("kbmgr", 3L, "ROLE_KB_MANAGER");
        when(kbMembershipService.listAccessibleKbIds(3L)).thenReturn(List.of(KB_ID));
        when(taskMapper.countTasks(any(), any(), any(), any(), any(), any(), eq(false), eq(List.of(KB_ID)))).thenReturn(1L);
        when(taskMapper.pageTasks(any(), any(), any(), any(), any(), any(), eq(false), eq(List.of(KB_ID)), anyLong(), anyLong()))
                .thenReturn(List.of(task(AsyncTaskResourceType.KB, KB_ID, KB_ID)));
        assertThat(service.page(null, null, null, null, null, null, 1, 10).getTotal()).isEqualTo(1L);

        // 没有任何可见知识库 → 空页（且不再查库）
        when(kbMembershipService.listAccessibleKbIds(3L)).thenReturn(List.of());
        assertThat(service.page(null, null, null, null, null, null, 1, 10).getRecords()).isEmpty();
    }
}
