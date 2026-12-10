package com.enterprise.kb.async.service;

import com.enterprise.kb.async.config.AsyncMessageProperties;
import com.enterprise.kb.async.config.AsyncTaskAlertProperties;
import com.enterprise.kb.async.constant.AsyncTaskType;
import com.enterprise.kb.async.dto.AsyncMessageResponse;
import com.enterprise.kb.async.entity.KbAsyncMessage;
import com.enterprise.kb.async.entity.KbAsyncTask;
import com.enterprise.kb.async.mapper.KbAsyncMessageMapper;
import com.enterprise.kb.async.mapper.KbAsyncTaskMapper;
import com.enterprise.kb.async.store.AsyncTaskLockStore;
import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.rbac.mapper.SysUserMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 【P2-27】异步任务告警站内消息服务。
 *
 * <p><b>告警来源</b>（只做站内消息，不接邮件/短信）：</p>
 * <ol>
 *     <li><b>任务失败</b>：由 {@link AsyncTaskService} 在任务置为 FAILED 时回调
 *         {@link #notifyTaskFailed(KbAsyncTask)}，给任务创建人推一条消息（含任务类型、任务ID 与失败原因摘要）；</li>
 *     <li><b>任务疑似卡住</b>：{@link #scanStuckTasks()} 定时扫描"状态 RUNNING 且创建时间超过
 *         {@code kb.async-task.alert.stuck-minutes}（默认 60 分钟）"的任务，同一任务只提醒一次
 *         （去重依据：消息表里已存在同任务同标题前缀的消息，因此无需给任务表加字段）。</li>
 * </ol>
 *
 * <p><b>接收人</b>：任务记录里存的是创建人用户名（{@code create_by}），消息表要求 {@code receiver_id}，
 * 因此这里按用户名查一次用户ID；查不到（用户已删除）就跳过并记日志——告警不能影响任务本身。</p>
 *
 * <p><b>站内消息的读语义</b>：列表<b>未读优先</b>；查看单条详情即标记已读（需求指定的交互）；
 * 另有"全部标为已读"批量操作。所有写操作都带 {@code read_flag = 0} 守卫，因此重复标记天然幂等。</p>
 *
 * <p><b>清理</b>：消息默认保留 {@code kb.async-message.expire-days}（90 天），定时分批删除（Redis 锁多实例互斥）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AsyncMessageService {

    /** 卡住告警标题前缀（去重依据） */
    public static final String STUCK_TITLE_PREFIX = "任务疑似卡住";

    /** 失败告警标题前缀 */
    public static final String FAILED_TITLE_PREFIX = "任务执行失败";

    /** 告警正文最大长度（与表结构一致） */
    private static final int CONTENT_MAX = 990;

    /** 单次清理最多轮数 */
    private static final int CLEAN_MAX_ROUNDS = 20;

    private final KbAsyncMessageMapper messageMapper;

    private final KbAsyncTaskMapper taskMapper;

    private final SysUserMapper sysUserMapper;

    private final AsyncMessageProperties properties;

    private final AsyncTaskAlertProperties alertProperties;

    private final AsyncTaskLockStore lockStore;

    // ------------------------------------------------------------------
    // 告警生成
    // ------------------------------------------------------------------

    /**
     * 任务失败告警（由任务中心在置为 FAILED 后回调）。
     *
     * @param task 任务实体
     * @return 是否成功生成消息（接收人缺失时为 false）
     */
    public boolean notifyTaskFailed(KbAsyncTask task) {
        if (task == null || task.getCreateBy() == null) {
            return false;
        }
        Long receiverId = sysUserMapper.selectIdByUsername(task.getCreateBy());
        if (receiverId == null) {
            log.warn("【P2-27】任务失败告警跳过：创建人已不存在 | taskId={} | createBy={}",
                    task.getTaskId(), task.getCreateBy());
            return false;
        }
        String title = FAILED_TITLE_PREFIX + "：" + AsyncTaskType.displayName(task.getTaskType());
        StringBuilder content = new StringBuilder();
        content.append("任务 ").append(task.getTaskId()).append(" 执行结束但存在失败条目。");
        content.append("类型：").append(AsyncTaskType.displayName(task.getTaskType())).append("；");
        content.append("进度：").append(task.getProcessedCount()).append("/").append(task.getTotalCount())
                .append("，失败 ").append(task.getFailedCount()).append(" 条。");
        if (task.getErrorSummary() != null && !task.getErrorSummary().isBlank()) {
            content.append("失败原因：").append(task.getErrorSummary());
        }
        content.append("请到「异步任务管理」查看详情。");
        return save(task.getTaskId(), receiverId, title, content.toString());
    }

    /**
     * 卡住任务扫描（定时 + 可手动调用）。
     *
     * @return 本次新增的告警消息数（未抢到锁返回 0）
     */
    public int scanStuckTasks() {
        Optional<String> token = lockStore.tryLockStuckScan(
                Duration.ofMillis(Math.max(1000L, properties.getLockTtl())));
        if (token.isEmpty()) {
            log.info("【P2-27】卡住任务扫描未抢到锁，跳过本次");
            return 0;
        }
        try {
            LocalDateTime deadline = LocalDateTime.now().minusMinutes(alertProperties.effectiveStuckMinutes());
            List<KbAsyncTask> stuck = taskMapper.selectStuckRunningTasks(deadline,
                    Math.max(1, alertProperties.getStuckScanLimit()));
            int created = 0;
            for (KbAsyncTask task : stuck) {
                if (notifyTaskStuck(task)) {
                    created++;
                }
            }
            if (created > 0) {
                log.warn("【P2-27】卡住任务扫描完成 | 命中={} | 新增告警={} | 阈值={}分钟",
                        stuck.size(), created, alertProperties.effectiveStuckMinutes());
            }
            return created;
        } finally {
            lockStore.releaseStuckScanLock(token.get());
        }
    }

    /**
     * 单个任务的卡住告警（同任务只发一次）。
     *
     * @param task 任务实体
     * @return 是否新增了消息
     */
    public boolean notifyTaskStuck(KbAsyncTask task) {
        if (task == null || task.getTaskId() == null || task.getCreateBy() == null) {
            return false;
        }
        if (messageMapper.countByTaskAndTitlePrefix(task.getTaskId(), STUCK_TITLE_PREFIX) > 0) {
            log.info("【P2-27】该任务已发过卡住告警，跳过 | taskId={}", task.getTaskId());
            return false;
        }
        Long receiverId = sysUserMapper.selectIdByUsername(task.getCreateBy());
        if (receiverId == null) {
            log.warn("【P2-27】卡住告警跳过：创建人已不存在 | taskId={} | createBy={}",
                    task.getTaskId(), task.getCreateBy());
            return false;
        }
        String title = STUCK_TITLE_PREFIX + "：" + AsyncTaskType.displayName(task.getTaskType());
        String content = "任务 " + task.getTaskId() + " 已运行超过 " + alertProperties.effectiveStuckMinutes()
                + " 分钟仍未结束（当前进度 " + task.getProcessedCount() + "/" + task.getTotalCount()
                + "）。可能是数据量较大，也可能执行实例异常退出；请到「异步任务管理」确认进度，"
                + "必要时取消后重新发起。";
        return save(task.getTaskId(), receiverId, title, content);
    }

    /**
     * 定时扫描卡住任务（默认每 10 分钟）。
     */
    @Scheduled(cron = "${kb.async-task.alert.stuck-cron:0 */10 * * * ?}")
    public void scheduledStuckScan() {
        if (!alertProperties.isStuckEnabled()) {
            log.info("【P2-27】卡住任务扫描已关闭（kb.async-task.alert.stuck-enabled=false）");
            return;
        }
        int created = scanStuckTasks();
        if (created > 0) {
            log.info("【P2-27】卡住任务扫描新增告警 {} 条", created);
        }
    }

    // ------------------------------------------------------------------
    // 查询与已读
    // ------------------------------------------------------------------

    /**
     * 分页查询当前用户的消息（未读优先）。
     *
     * @param receiverId 接收人
     * @param readFlag   已读过滤（可空：全部）
     * @param current    页码
     * @param size       每页条数（上限 100）
     * @return 分页结果
     */
    public PageResult<AsyncMessageResponse> page(Long receiverId, Integer readFlag, long current, long size) {
        long pageNo = Math.max(1L, current);
        long pageSize = Math.min(100L, Math.max(1L, size));
        long total = messageMapper.countMessages(receiverId, readFlag);
        List<AsyncMessageResponse> records = messageMapper
                .pageMessages(receiverId, readFlag, (pageNo - 1) * pageSize, pageSize)
                .stream().map(AsyncMessageResponse::of).toList();
        return new PageResult<>(records, total, pageNo, pageSize);
    }

    /**
     * 未读消息数。
     *
     * @param receiverId 接收人
     * @return 未读条数
     */
    public long unreadCount(Long receiverId) {
        return messageMapper.countUnread(receiverId);
    }

    /**
     * 查看消息详情并标记已读（仅限本人消息）。
     *
     * @param msgId      消息ID
     * @param receiverId 接收人
     * @return 消息详情
     */
    public AsyncMessageResponse readAndGet(Long msgId, Long receiverId) {
        KbAsyncMessage message = messageMapper.selectById(msgId);
        if (message == null || !receiverId.equals(message.getReceiverId())) {
            throw new BusinessException(ResultCode.ASYNC_MESSAGE_NOT_FOUND);
        }
        int rows = messageMapper.markRead(msgId, receiverId);
        if (rows > 0) {
            message.setReadFlag(1);
            log.info("【P2-27】消息已标记已读 | msgId={} | receiverId={}", msgId, receiverId);
        }
        return AsyncMessageResponse.of(message);
    }

    /**
     * 批量标记当前用户全部未读消息为已读。
     *
     * @param receiverId 接收人
     * @return 本次标记条数
     */
    public int markAllRead(Long receiverId) {
        int rows = messageMapper.markAllRead(receiverId);
        log.info("【P2-27】批量标记已读 | receiverId={} | 条数={}", receiverId, rows);
        return rows;
    }

    // ------------------------------------------------------------------
    // 过期清理
    // ------------------------------------------------------------------

    /**
     * 定时清理过期消息（默认每天 03:00）。
     */
    @Scheduled(cron = "${kb.async-message.clean-cron:0 0 3 * * ?}")
    public void scheduledCleanExpired() {
        if (!properties.isCleanEnabled()) {
            log.info("【P2-27】消息过期清理已关闭（kb.async-message.clean-enabled=false）");
            return;
        }
        int deleted = cleanExpired();
        log.info("【P2-27】消息过期清理完成 | 删除 {} 条", deleted);
    }

    /**
     * 执行一次过期清理（手动/定时共用）。
     *
     * @return 删除条数（未抢到锁返回 0）
     */
    public int cleanExpired() {
        Optional<String> token = lockStore.tryLockMessageClean(
                Duration.ofMillis(Math.max(1000L, properties.getLockTtl())));
        if (token.isEmpty()) {
            log.info("【P2-27】消息过期清理未抢到锁，跳过本次");
            return 0;
        }
        LocalDateTime before = LocalDateTime.now().minusDays(properties.effectiveExpireDays());
        int deleted = 0;
        try {
            int batch = Math.max(1, properties.getCleanBatchSize());
            for (int round = 0; round < CLEAN_MAX_ROUNDS; round++) {
                int rows = messageMapper.deleteExpired(before, batch);
                deleted += rows;
                if (rows < batch) {
                    break;
                }
            }
        } finally {
            lockStore.releaseMessageCleanLock(token.get());
        }
        return deleted;
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    /**
     * 落库一条消息（内容超长截断；失败只记日志，绝不影响调用方流程）。
     *
     * @param taskId     任务ID
     * @param receiverId 接收人
     * @param title      标题
     * @param content    正文
     * @return 是否写入成功
     */
    private boolean save(String taskId, Long receiverId, String title, String content) {
        try {
            KbAsyncMessage message = new KbAsyncMessage();
            message.setTaskId(taskId);
            message.setTitle(title.length() > 200 ? title.substring(0, 200) : title);
            message.setContent(content == null ? null
                    : (content.length() > CONTENT_MAX ? content.substring(0, CONTENT_MAX) + "…" : content));
            message.setReadFlag(0);
            message.setReceiverId(receiverId);
            message.setCreateTime(LocalDateTime.now());
            messageMapper.insert(message);
            log.info("【P2-27】已生成任务告警消息 | msgId={} | taskId={} | receiverId={} | title={}",
                    message.getMsgId(), taskId, receiverId, title);
            return true;
        } catch (Exception ex) {
            log.warn("【P2-27】告警消息写入失败（不影响任务本身） | taskId={} | 原因={}", taskId, ex.getMessage());
            return false;
        }
    }
}
