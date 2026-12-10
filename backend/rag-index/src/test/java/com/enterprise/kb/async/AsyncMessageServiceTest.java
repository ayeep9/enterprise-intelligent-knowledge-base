package com.enterprise.kb.async;

import com.enterprise.kb.async.config.AsyncMessageProperties;
import com.enterprise.kb.async.config.AsyncTaskAlertProperties;
import com.enterprise.kb.async.constant.AsyncTaskStatus;
import com.enterprise.kb.async.constant.AsyncTaskType;
import com.enterprise.kb.async.dto.AsyncMessageResponse;
import com.enterprise.kb.async.entity.KbAsyncMessage;
import com.enterprise.kb.async.entity.KbAsyncTask;
import com.enterprise.kb.async.mapper.KbAsyncMessageMapper;
import com.enterprise.kb.async.mapper.KbAsyncTaskMapper;
import com.enterprise.kb.async.service.AsyncMessageService;
import com.enterprise.kb.async.store.AsyncTaskLockStore;
import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.rbac.mapper.SysUserMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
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
 * 【P2-27】任务告警站内消息服务单元测试。
 *
 * <p>覆盖：失败任务告警（接收人换算、内容摘要、创建人缺失跳过）、卡住任务扫描（阈值、去重、锁）、
 * 未读优先分页、单条已读与归属校验、批量已读、过期清理。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P2-27：任务告警消息服务")
@org.junit.jupiter.api.Tag("unit")
class AsyncMessageServiceTest {

    private static final Long RECEIVER_ID = 9L;

    private final KbAsyncMessageMapper messageMapper = mock(KbAsyncMessageMapper.class);

    private final KbAsyncTaskMapper taskMapper = mock(KbAsyncTaskMapper.class);

    private final SysUserMapper sysUserMapper = mock(SysUserMapper.class);

    private final AsyncMessageProperties properties = new AsyncMessageProperties();

    private final AsyncTaskAlertProperties alertProperties = new AsyncTaskAlertProperties();

    private final AsyncTaskLockStore lockStore = mock(AsyncTaskLockStore.class);

    private AsyncMessageService service;

    @BeforeEach
    void setUp() {
        properties.setExpireDays(90);
        properties.setCleanBatchSize(2);
        alertProperties.setStuckMinutes(60);
        service = new AsyncMessageService(messageMapper, taskMapper, sysUserMapper, properties,
                alertProperties, lockStore);
    }

    /**
     * 构造任务实体。
     *
     * @param status 状态
     * @param failed 失败数
     * @return 任务
     */
    private KbAsyncTask task(String status, int failed) {
        KbAsyncTask task = new KbAsyncTask();
        task.setTaskId("task-1");
        task.setTaskType(AsyncTaskType.KB_COUNT_RECALC);
        task.setStatus(status);
        task.setTotalCount(10);
        task.setProcessedCount(10);
        task.setFailedCount(failed);
        task.setCreateBy("admin");
        task.setCreateTime(LocalDateTime.now().minusHours(2));
        return task;
    }

    // ==================================================================
    // TC-M1：失败告警
    // ==================================================================

    @Test
    @DisplayName("TC-M1：任务失败 → 给创建人写一条站内消息（标题含类型、正文含进度与失败原因）")
    void shouldNotifyTaskFailed() {
        when(sysUserMapper.selectIdByUsername("admin")).thenReturn(RECEIVER_ID);
        KbAsyncTask task = task(AsyncTaskStatus.FAILED, 2);
        task.setErrorSummary("批量恢复完成：总数=2 | 失败=1");
        when(messageMapper.insert(anyMessage())).thenReturn(1);

        boolean created = service.notifyTaskFailed(task);

        assertThat(created).isTrue();
        ArgumentCaptor<KbAsyncMessage> captor = ArgumentCaptor.forClass(KbAsyncMessage.class);
        verify(messageMapper).insert(captor.capture());
        KbAsyncMessage saved = captor.getValue();
        assertThat(saved.getTaskId()).isEqualTo("task-1");
        assertThat(saved.getReceiverId()).isEqualTo(RECEIVER_ID);
        assertThat(saved.getTitle()).startsWith(AsyncMessageService.FAILED_TITLE_PREFIX)
                .contains("知识库计数全量重算");
        assertThat(saved.getContent()).contains("task-1").contains("10/10").contains("失败 2 条")
                .contains("批量恢复完成：总数=2 | 失败=1");
        assertThat(saved.getReadFlag()).isZero();
        assertThat(saved.getCreateTime()).isNotNull();
    }

    @Test
    @DisplayName("TC-M1：创建人已不存在 / 无创建人 / 无异常摘要时安全跳过或降级")
    void shouldSkipWhenReceiverMissing() {
        when(sysUserMapper.selectIdByUsername("admin")).thenReturn(null);
        assertThat(service.notifyTaskFailed(task(AsyncTaskStatus.FAILED, 1))).isFalse();
        verify(messageMapper, never()).insert(anyMessage());

        KbAsyncTask noCreator = task(AsyncTaskStatus.FAILED, 1);
        noCreator.setCreateBy(null);
        assertThat(service.notifyTaskFailed(noCreator)).isFalse();

        // 有接收人但没有 errorSummary：消息仍应生成（只是不含失败原因）
        when(sysUserMapper.selectIdByUsername("admin")).thenReturn(RECEIVER_ID);
        when(messageMapper.insert(anyMessage())).thenReturn(1);
        assertThat(service.notifyTaskFailed(task(AsyncTaskStatus.FAILED, 1))).isTrue();
    }

    @Test
    @DisplayName("TC-M1：写入异常不影响调用方（返回 false 而非抛出）")
    void shouldSwallowInsertFailure() {
        when(sysUserMapper.selectIdByUsername("admin")).thenReturn(RECEIVER_ID);
        when(messageMapper.insert(anyMessage()))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("db down"));

        assertThat(service.notifyTaskFailed(task(AsyncTaskStatus.FAILED, 1))).isFalse();
    }

    // ==================================================================
    // TC-M2：卡住扫描
    // ==================================================================

    @Test
    @DisplayName("TC-M2：扫描 RUNNING 超阈值任务 → 生成卡住告警（阈值按配置换算成时间上界）")
    void shouldScanStuckTasks() {
        when(lockStore.tryLockStuckScan(any(Duration.class))).thenReturn(Optional.of("token"));
        KbAsyncTask stuck = task(AsyncTaskStatus.RUNNING, 0);
        when(taskMapper.selectStuckRunningTasks(any(LocalDateTime.class), anyInt())).thenReturn(List.of(stuck));
        when(messageMapper.countByTaskAndTitlePrefix("task-1", AsyncMessageService.STUCK_TITLE_PREFIX)).thenReturn(0L);
        when(sysUserMapper.selectIdByUsername("admin")).thenReturn(RECEIVER_ID);
        when(messageMapper.insert(anyMessage())).thenReturn(1);

        int created = service.scanStuckTasks();

        assertThat(created).isEqualTo(1);
        ArgumentCaptor<KbAsyncMessage> captor = ArgumentCaptor.forClass(KbAsyncMessage.class);
        verify(messageMapper).insert(captor.capture());
        assertThat(captor.getValue().getTitle()).startsWith(AsyncMessageService.STUCK_TITLE_PREFIX);
        assertThat(captor.getValue().getContent()).contains("超过 60 分钟");
        verify(lockStore).releaseStuckScanLock("token");
    }

    @Test
    @DisplayName("TC-M2：同一任务已提醒过不再重复发；未抢到锁直接返回 0")
    void shouldDedupeAndRespectLock() {
        when(lockStore.tryLockStuckScan(any(Duration.class))).thenReturn(Optional.of("token"));
        when(taskMapper.selectStuckRunningTasks(any(LocalDateTime.class), anyInt()))
                .thenReturn(List.of(task(AsyncTaskStatus.RUNNING, 0)));
        when(messageMapper.countByTaskAndTitlePrefix(anyString(), anyString())).thenReturn(1L);

        assertThat(service.scanStuckTasks()).isZero();
        verify(messageMapper, never()).insert(anyMessage());

        when(lockStore.tryLockStuckScan(any(Duration.class))).thenReturn(Optional.empty());
        assertThat(service.scanStuckTasks()).isZero();
        verify(taskMapper, times(1)).selectStuckRunningTasks(any(), anyInt());
    }

    @Test
    @DisplayName("TC-M2：阈值配置为 0 时按 1 分钟生效（防呆）")
    void shouldClampStuckMinutes() {
        alertProperties.setStuckMinutes(0);
        assertThat(alertProperties.effectiveStuckMinutes()).isEqualTo(1);
        properties.setExpireDays(0);
        assertThat(properties.effectiveExpireDays()).isEqualTo(1);
    }

    // ==================================================================
    // TC-M3：查询与已读
    // ==================================================================

    @Test
    @DisplayName("TC-M3：分页返回当前用户消息（未读优先排序由 SQL 保证，此处校验透传与转换）")
    void shouldPageMessages() {
        KbAsyncMessage unread = new KbAsyncMessage();
        unread.setMsgId(1234567890123456789L);
        unread.setTaskId("task-1");
        unread.setTitle("任务执行失败");
        unread.setReadFlag(0);
        unread.setReceiverId(RECEIVER_ID);
        unread.setCreateTime(LocalDateTime.now());
        when(messageMapper.countMessages(RECEIVER_ID, 0)).thenReturn(1L);
        when(messageMapper.pageMessages(eq(RECEIVER_ID), eq(0), anyLong(), anyLong())).thenReturn(List.of(unread));

        PageResult<AsyncMessageResponse> page = service.page(RECEIVER_ID, 0, 1, 10);

        assertThat(page.getTotal()).isEqualTo(1);
        assertThat(page.getRecords()).hasSize(1);
        AsyncMessageResponse record = page.getRecords().get(0);
        assertThat(record.getMsgId()).isEqualTo("1234567890123456789");
        assertThat(record.isReadFlag()).isFalse();
        assertThat(record.getTaskId()).isEqualTo("task-1");
    }

    @Test
    @DisplayName("TC-M3：查看消息即标记已读；重复查看幂等；他人消息 → 30017")
    void shouldReadAndValidateOwnership() {
        KbAsyncMessage message = new KbAsyncMessage();
        message.setMsgId(1L);
        message.setReceiverId(RECEIVER_ID);
        message.setReadFlag(0);
        when(messageMapper.selectById(1L)).thenReturn(message);
        when(messageMapper.markRead(1L, RECEIVER_ID)).thenReturn(1);

        AsyncMessageResponse first = service.readAndGet(1L, RECEIVER_ID);
        assertThat(first.isReadFlag()).isTrue();
        verify(messageMapper, times(1)).markRead(1L, RECEIVER_ID);

        // 已读时 UPDATE 影响 0 行（SQL 带 read_flag = 0 守卫），服务仍返回已读状态
        when(messageMapper.markRead(1L, RECEIVER_ID)).thenReturn(0);
        assertThat(service.readAndGet(1L, RECEIVER_ID).isReadFlag()).isTrue();

        // 他人的消息 / 不存在的消息
        KbAsyncMessage other = new KbAsyncMessage();
        other.setMsgId(2L);
        other.setReceiverId(999L);
        when(messageMapper.selectById(2L)).thenReturn(other);
        assertThatThrownBy(() -> service.readAndGet(2L, RECEIVER_ID))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.ASYNC_MESSAGE_NOT_FOUND.getCode());
        when(messageMapper.selectById(3L)).thenReturn(null);
        assertThatThrownBy(() -> service.readAndGet(3L, RECEIVER_ID))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("TC-M3：批量标记已读返回条数；未读计数透传")
    void shouldMarkAllReadAndCountUnread() {
        when(messageMapper.markAllRead(RECEIVER_ID)).thenReturn(5);
        assertThat(service.markAllRead(RECEIVER_ID)).isEqualTo(5);

        when(messageMapper.countUnread(RECEIVER_ID)).thenReturn(3L);
        assertThat(service.unreadCount(RECEIVER_ID)).isEqualTo(3L);
    }

    // ==================================================================
    // TC-M4：过期清理
    // ==================================================================

    @Test
    @DisplayName("TC-M4：过期消息分批清理（未满一批即停）；未抢到锁返回 0；关闭时不执行")
    void shouldCleanExpiredMessages() {
        when(lockStore.tryLockMessageClean(any(Duration.class))).thenReturn(Optional.of("token"));
        when(messageMapper.deleteExpired(any(LocalDateTime.class), eq(2))).thenReturn(2, 1);

        assertThat(service.cleanExpired()).isEqualTo(3);
        verify(messageMapper, times(2)).deleteExpired(any(LocalDateTime.class), eq(2));
        verify(lockStore).releaseMessageCleanLock("token");

        when(lockStore.tryLockMessageClean(any(Duration.class))).thenReturn(Optional.empty());
        assertThat(service.cleanExpired()).isZero();

        properties.setCleanEnabled(false);
        service.scheduledCleanExpired();
        verify(messageMapper, times(2)).deleteExpired(any(), anyInt());
    }
    /**
     * 无参匹配器（放在独立方法里返回确定类型，避免 BaseMapper.insert 的 T / Collection<T> 重载歧义）
     *
     * @return 任意消息
     */
    private KbAsyncMessage anyMessage() {
        return ArgumentMatchers.any();
    }
}