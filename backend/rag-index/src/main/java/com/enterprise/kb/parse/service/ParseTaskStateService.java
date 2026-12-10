package com.enterprise.kb.parse.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.enterprise.kb.parse.config.ParseTaskProperties;
import com.enterprise.kb.parse.entity.KbDocumentParseDl;
import com.enterprise.kb.parse.entity.KbDocumentParseTask;
import com.enterprise.kb.parse.mapper.KbDocumentParseDlMapper;
import com.enterprise.kb.parse.mapper.KbDocumentParseTaskMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/**
 * 【P2-16】解析任务的状态流转（唯一写任务表状态的地方）。
 *
 * <p><b>为什么单独抽一层</b>：任务状态变更涉及"任务表 + 死信表"两张表的原子性
 * （达到上限时必须"写死信 + 置死信状态"同生共死），而 Spring 的 {@code @Transactional}
 * 对同类内部调用不生效——如果把这些方法写在 {@link ParseTaskScheduler} 里，
 * 调度器自己调自己就会静默失去事务。抽成独立的 Bean 后，调用必然经过代理，事务真实生效。</p>
 *
 * <p><b>事务边界（重要）</b>：事务只包住<b>状态更新</b>，绝不包住解析业务逻辑。
 * 解析要读对象存储、跑 Tika、批量写切片，耗时从毫秒到分钟级；
 * 把它放进事务会长时间占用数据库连接并放大锁竞争，也会让"超时"变得不可控。</p>
 *
 * <p><b>状态更新一律用显式 SET</b>：全局更新策略是 {@code not_null}，
 * {@code updateById} 无法把 {@code error_msg/error_stack} 清回 NULL，
 * 于是"失败后重试成功"会残留上一次的错误现场（与 P1 阶段
 * {@code DocumentParsePersistence} 踩过的坑一致）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ParseTaskStateService {

    /** error_msg 列长度上限（VARCHAR(512)），超长需截断，否则写库直接报错 */
    private static final int ERROR_MSG_MAX_LENGTH = 512;

    private final KbDocumentParseTaskMapper taskMapper;
    private final KbDocumentParseDlMapper dlMapper;
    private final ParseTaskProperties properties;

    // ==================================================================
    // 1) 抢占与成功
    // ==================================================================

    /**
     * 原子抢占任务（0 → 1）。
     *
     * @param taskId 任务ID
     * @return 影响行数；1 表示抢占成功，0 表示已被其它实例/线程抢走或状态已变
     */
    public int claim(Long taskId) {
        return taskMapper.claimTask(taskId, LocalDateTime.now());
    }

    /**
     * 标记任务成功（解析完成、切片已落库）。
     *
     * @param taskId     任务ID
     * @param durationMs 本次执行耗时（毫秒）
     * @param note       备注（正常成功传 null；"文档已删除无需解析"这类特殊情况写明原因）
     */
    public void markSuccess(Long taskId, long durationMs, String note) {
        LocalDateTime now = LocalDateTime.now();
        taskMapper.update(null, Wrappers.<KbDocumentParseTask>lambdaUpdate()
                .eq(KbDocumentParseTask::getId, taskId)
                .set(KbDocumentParseTask::getTaskStatus, KbDocumentParseTask.STATUS_SUCCESS)
                .set(KbDocumentParseTask::getFinishedAt, now)
                .set(KbDocumentParseTask::getDurationMs, durationMs)
                .set(KbDocumentParseTask::getNextExecuteTime, null)
                .set(KbDocumentParseTask::getErrorMsg, note)
                .set(KbDocumentParseTask::getErrorStack, null)
                .set(KbDocumentParseTask::getUpdateTime, now));
        log.info("解析任务成功 | taskId={} | 耗时={}ms | 备注={}", taskId, durationMs, note);
    }

    // ==================================================================
    // 2) 失败 / 超时 → 退避重试 或 死信
    // ==================================================================

    /**
     * 处理一次失败（含超时）：未达最大重试次数则退避重排，达到则转入死信。
     *
     * <p><b>退避公式</b>：第 n 次失败后延后 {@code n × retry-backoff-seconds} 秒
     * （与 P2-03 死信补偿保持一致）。</p>
     *
     * <p><b>死信事务</b>：写死信记录与把任务置为死信在同一事务内完成，
     * 不会出现"任务已死信但死信表没有现场"或反之的半成品状态。
     * 死信表在 doc_id 上有唯一键，因此写入前先删同文档的历史死信（幂等）。</p>
     *
     * @param task       任务（调用方已抢占，status = 1）
     * @param errorMsg   失败原因（摘要）
     * @param errorStack 失败堆栈（完整现场，可为空）
     * @param timeout    是否属于执行超时（决定写入状态 4 还是 3）
     * @param durationMs 本次执行耗时（毫秒）
     * @return 处理后的任务行（含新的状态与下次执行时间），供调用方投递延迟队列
     */
    @Transactional(rollbackFor = Exception.class)
    public KbDocumentParseTask handleFailure(KbDocumentParseTask task,
                                             String errorMsg,
                                             String errorStack,
                                             boolean timeout,
                                             long durationMs) {
        LocalDateTime now = LocalDateTime.now();
        int retried = (task.getRetryCount() == null ? 0 : task.getRetryCount()) + 1;
        int maxRetry = task.getMaxRetry() == null ? Math.max(1, properties.getMaxRetry()) : task.getMaxRetry();
        String message = truncate(errorMsg);
        String stack = truncateStack(errorStack);

        if (retried >= maxRetry) {
            return moveToDeadLetter(task, retried, maxRetry, message, stack, now, durationMs);
        }

        long backoffSeconds = Math.max(1L, properties.getRetryBackoffSeconds()) * retried;
        LocalDateTime next = now.plusSeconds(backoffSeconds);
        int status = timeout ? KbDocumentParseTask.STATUS_TIMEOUT : KbDocumentParseTask.STATUS_FAILED_RETRY;
        taskMapper.update(null, Wrappers.<KbDocumentParseTask>lambdaUpdate()
                .eq(KbDocumentParseTask::getId, task.getId())
                .set(KbDocumentParseTask::getTaskStatus, status)
                .set(KbDocumentParseTask::getRetryCount, retried)
                .set(KbDocumentParseTask::getNextExecuteTime, next)
                .set(KbDocumentParseTask::getErrorMsg, message)
                .set(KbDocumentParseTask::getErrorStack, stack)
                .set(KbDocumentParseTask::getFinishedAt, now)
                .set(KbDocumentParseTask::getDurationMs, durationMs)
                .set(KbDocumentParseTask::getUpdateTime, now));
        log.warn("解析任务失败，将退避重试 | taskId={} | docId={} | 第 {}/{} 次 | 退避={}s | 超时={} | 原因={}",
                task.getId(), task.getDocId(), retried, maxRetry, backoffSeconds, timeout, message);
        return reload(task.getId(), status, retried, next, message, stack, now, durationMs);
    }

    /**
     * 把任务转入死信（写死信记录 + 任务置 5，同一事务）。
     *
     * @param task        任务
     * @param retried     已重试次数
     * @param maxRetry    最大重试次数
     * @param message     失败原因
     * @param stack       失败堆栈
     * @param now         当前时间
     * @param durationMs  本次执行耗时
     * @return 处理后的任务行
     */
    private KbDocumentParseTask moveToDeadLetter(KbDocumentParseTask task, int retried, int maxRetry,
                                                 String message, String stack, LocalDateTime now, long durationMs) {
        // 死信原因带上"为什么进死信"，运维不需要再去猜 error_msg 是第几次失败
        String deadMessage = truncate("已达最大重试次数(" + maxRetry + ")，已转入死信，可在死信列表手动重试；"
                + "最后一次失败：" + message);
        // 唯一键 uk_parse_dl_doc：同文档只保留一条死信，先删后插保证幂等
        dlMapper.delete(Wrappers.<KbDocumentParseDl>lambdaQuery().eq(KbDocumentParseDl::getDocId, task.getDocId()));

        KbDocumentParseDl dead = new KbDocumentParseDl();
        dead.setTaskId(task.getId());
        dead.setDocId(task.getDocId());
        dead.setKbId(task.getKbId());
        dead.setRetryCount(retried);
        dead.setMaxRetry(maxRetry);
        dead.setErrorMsg(deadMessage);
        dead.setErrorStack(stack);
        dead.setCreateTime(now);
        dead.setUpdateTime(now);
        dlMapper.insert(dead);

        taskMapper.update(null, Wrappers.<KbDocumentParseTask>lambdaUpdate()
                .eq(KbDocumentParseTask::getId, task.getId())
                .set(KbDocumentParseTask::getTaskStatus, KbDocumentParseTask.STATUS_DEAD)
                .set(KbDocumentParseTask::getRetryCount, retried)
                .set(KbDocumentParseTask::getNextExecuteTime, null)
                .set(KbDocumentParseTask::getErrorMsg, deadMessage)
                .set(KbDocumentParseTask::getErrorStack, stack)
                .set(KbDocumentParseTask::getFinishedAt, now)
                .set(KbDocumentParseTask::getDurationMs, durationMs)
                .set(KbDocumentParseTask::getUpdateTime, now));

        log.error("解析任务达到最大重试次数，已转入死信 | taskId={} | docId={} | 重试={}/{} | 原因={}",
                task.getId(), task.getDocId(), retried, maxRetry, message);
        return reload(task.getId(), KbDocumentParseTask.STATUS_DEAD, retried, null, deadMessage, stack, now, durationMs);
    }

    /**
     * 把「运行中」的任务放回排队（不是失败：解析入口让位给正在跑的其它解析）。
     *
     * @param task        任务
     * @param deferSeconds 让位等待秒数
     * @return 下次执行时间；放回失败（状态已变）时返回 null
     */
    public LocalDateTime defer(KbDocumentParseTask task, long deferSeconds) {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime next = now.plusSeconds(Math.max(1L, deferSeconds));
        int updated = taskMapper.releaseToQueue(task.getId(), now, next);
        if (updated == 0) {
            log.warn("解析任务让位失败（状态已不是运行中，可能已被人工重试或超时回收） | taskId={}", task.getId());
            return null;
        }
        log.info("解析任务让位：文档正被其它入口解析，稍后重试 | taskId={} | docId={} | 下次执行={}",
                task.getId(), task.getDocId(), next);
        return next;
    }

    // ==================================================================
    // 3) 人工重试（普通任务 / 死信复活）
    // ==================================================================

    /**
     * 手动重试普通任务：重置重试计数与错误现场，状态回到排队。
     *
     * <p>刻意不允许对「运行中」的任务重置（条件 {@code task_status <> 1}）：
     * 重置会清掉重试预算，而正在跑的那次执行随后仍可能写失败，
     * 造成"用户以为已重置、实际又被计一次"的错觉。</p>
     *
     * @param taskId 任务ID
     * @return 影响行数；0 表示任务不存在或仍在运行中
     */
    public int resetForManualRetry(Long taskId) {
        LocalDateTime now = LocalDateTime.now();
        return taskMapper.update(null, Wrappers.<KbDocumentParseTask>lambdaUpdate()
                .eq(KbDocumentParseTask::getId, taskId)
                .ne(KbDocumentParseTask::getTaskStatus, KbDocumentParseTask.STATUS_RUNNING)
                .set(KbDocumentParseTask::getTaskStatus, KbDocumentParseTask.STATUS_QUEUED)
                .set(KbDocumentParseTask::getRetryCount, 0)
                .set(KbDocumentParseTask::getNextExecuteTime, now)
                .set(KbDocumentParseTask::getErrorMsg, null)
                .set(KbDocumentParseTask::getErrorStack, null)
                .set(KbDocumentParseTask::getStartedAt, null)
                .set(KbDocumentParseTask::getFinishedAt, null)
                .set(KbDocumentParseTask::getDurationMs, null)
                .set(KbDocumentParseTask::getUpdateTime, now));
    }

    /**
     * 死信复活：删除死信记录并把原任务重置回排队（同一事务）。
     *
     * <p>删除 SQL 的 {@code WHERE id = ?} 是关键：并发重复点击时只有一个请求能删掉这一行，
     * 另一个影响行数为 0 并直接返回"已被处理"，因此不会出现"一次死信被重试两次"。</p>
     *
     * @param dlId 死信ID
     * @return 复活后的任务；死信或任务不存在时返回 null
     */
    @Transactional(rollbackFor = Exception.class)
    public KbDocumentParseTask reviveFromDeadLetter(Long dlId) {
        KbDocumentParseDl dead = dlMapper.selectById(dlId);
        if (dead == null) {
            return null;
        }
        int deleted = dlMapper.deleteById(dlId);
        if (deleted == 0) {
            return null;
        }
        if (dead.getTaskId() == null) {
            log.warn("死信记录缺少原任务ID，无法复活 | dlId={} | docId={}", dlId, dead.getDocId());
            return null;
        }
        int updated = resetForManualRetry(dead.getTaskId());
        if (updated == 0) {
            log.warn("死信对应的任务不存在或仍在运行中，复活未生效 | dlId={} | taskId={}", dlId, dead.getTaskId());
            return null;
        }
        return taskMapper.selectById(dead.getTaskId());
    }

    // ==================================================================
    // 4) 内部工具
    // ==================================================================

    /**
     * 重新装配一份任务视图（避免为了取最新状态再查一次库）。
     *
     * @param taskId     任务ID
     * @param status     新状态
     * @param retried    新重试次数
     * @param next       下次执行时间
     * @param message    失败原因
     * @param stack      失败堆栈
     * @param now        当前时间
     * @param durationMs 耗时
     * @return 任务视图
     */
    private KbDocumentParseTask reload(Long taskId,
                                       int status,
                                       int retried,
                                       LocalDateTime next,
                                       String message,
                                       String stack,
                                       LocalDateTime now,
                                       long durationMs) {
        KbDocumentParseTask view = new KbDocumentParseTask();
        view.setId(taskId);
        view.setTaskStatus(status);
        view.setRetryCount(retried);
        view.setNextExecuteTime(next);
        view.setErrorMsg(message);
        view.setErrorStack(stack);
        view.setFinishedAt(now);
        view.setDurationMs(durationMs);
        return view;
    }

    /**
     * 截断失败原因（列宽 512）。
     *
     * @param message 原始信息
     * @return 截断后的信息
     */
    private String truncate(String message) {
        if (message == null) {
            return null;
        }
        if (message.length() <= ERROR_MSG_MAX_LENGTH) {
            return message;
        }
        return message.substring(0, ERROR_MSG_MAX_LENGTH - 3) + "...";
    }

    /**
     * 截断失败堆栈（防止兆级字符串写库）。
     *
     * @param stack 原始堆栈
     * @return 截断后的堆栈
     */
    private String truncateStack(String stack) {
        if (stack == null) {
            return null;
        }
        int max = Math.max(1000, properties.maxStackChars());
        if (stack.length() <= max) {
            return stack;
        }
        return stack.substring(0, max) + "\n...(堆栈过长已截断)";
    }
}
