package com.enterprise.kb.async.service;

import com.enterprise.kb.async.config.AsyncTaskProperties;
import com.enterprise.kb.async.constant.AsyncTaskResourceType;
import com.enterprise.kb.async.constant.AsyncTaskStatus;
import com.enterprise.kb.async.constant.AsyncTaskType;
import com.enterprise.kb.async.dto.AsyncTaskDetailResponse;
import com.enterprise.kb.async.dto.AsyncTaskResponse;
import com.enterprise.kb.async.entity.KbAsyncTask;
import com.enterprise.kb.async.mapper.KbAsyncTaskMapper;
import com.enterprise.kb.async.store.AsyncTaskLockStore;
import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.security.LoginUser;
import com.enterprise.kb.knowledgebase.service.KbMembershipService;
import com.enterprise.kb.common.security.SecurityUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 【P2-26】异步任务中心基础服务：记录创建、进度上报、状态流转、取消、过期清理。
 *
 * <p><b>定位</b>：这是"任务记录与观测"的底座，<b>不接管业务执行</b>——
 * 业务方（如文档批量恢复）仍用自己的线程池与 Redis 快照执行，只是把生命周期同步到这里，
 * 从而获得"重启不丢、可检索、可取消、失败原因留存"的能力。约束要求"不改动现有同步接口、
 * 不重构现有定时任务调度器"，本服务因此只做被调用方。</p>
 *
 * <p><b>状态口径</b>：{@code PENDING → RUNNING → SUCCESS/FAILED/CANCELLED}；
 * 有失败条目即 {@code FAILED}（前端一眼能看出"这批操作没全成功"），
 * {@code errorSummary} 保留失败原因摘要；全部成功为 {@code SUCCESS}。</p>
 *
 * <p><b>取消语义</b>：取消只把记录置为 {@code CANCELLED}（幂等：重复取消不再报错）；
 * 真正的"停止执行"由业务循环每轮调用 {@link #isCancelled} 自行退出——
 * 这样服务层不依赖任何具体业务类型，业务也可选择"跑完当前条目再停"这种更安全的粒度。</p>
 *
 * <p><b>并发保护</b>：同一任务重复执行由 {@link AsyncTaskLockStore} 的 Redis 锁兜住
 * （抢不到锁的执行方应跳过），定时清理同样加锁保证多实例互斥。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AsyncTaskService {

    /** 单次清理的最多轮数（防止清理把一次调度拖太久） */
    private static final int CLEAN_MAX_ROUNDS = 20;

    /** 异常摘要最大长度（与表结构一致，超出截断） */
    private static final int ERROR_SUMMARY_MAX = 990;

    /** doc_ids 最多记录多少个（列表页展示用；批量接口上限 50，这里给足余量） */
    private static final int DOC_IDS_MAX = 200;

    private final KbAsyncTaskMapper taskMapper;

    private final AsyncTaskLockStore lockStore;

    private final AsyncTaskProperties properties;

    private final ObjectMapper objectMapper;

    /**
     * 【P2-27】任务失败时的站内告警（只做通知，不参与状态流转）。
     *
     * <p>依赖方向是单向的：任务服务调用消息服务发告警；消息服务只依赖任务 Mapper（扫描卡住任务），
     * 不反向依赖任务服务，因此不存在构造器循环依赖。</p>
     */
    private final AsyncMessageService messageService;

    /** 【P2-28】查询任务时的数据权限校验（任务绑定的知识库/文档是否对当前用户可见） */
    private final KbMembershipService kbMembershipService;

    // ------------------------------------------------------------------
    // 创建 / 状态流转
    // ------------------------------------------------------------------

    /**
     * 创建任务记录（状态 PENDING；由业务方随后开始执行并上报进度）。
     *
     * <p>不绑定资源的重载：等价于"全局任务"（仅管理员可查看）。
     * 新接入的任务应优先使用带 {@code resourceType/resourceId} 的重载。</p>
     *
     * @param taskType 任务类型（见 {@link AsyncTaskType}）
     * @param kbId     关联知识库ID（可空）
     * @param docIds   关联文档ID列表（可空）
     * @param total    总条目数
     * @return 任务记录
     */
    public KbAsyncTask create(String taskType, Long kbId, List<Long> docIds, int total) {
        return create(taskType, null, null, kbId, docIds, total);
    }

    /**
     * 【P2-28】创建任务记录并<b>绑定资源</b>（状态 PENDING）。
     *
     * <p>资源绑定在创建时就确定，之后<b>不可修改</b>（没有对应的更新方法），
     * 这是"任务归属不可篡改"的实现基础：用户查询任务时按该绑定做数据权限校验。</p>
     *
     * @param taskType     任务类型
     * @param resourceType 资源类型（KB/DOC/VECTOR_DL；null=全局任务）
     * @param resourceId   资源ID（kbId 或 docId；null=全局任务）
     * @param kbId         关联知识库ID（可空；文档类批量任务也带上所属库，便于按库判权）
     * @param docIds       关联文档ID列表（可空）
     * @param total        总条目数
     * @return 任务记录
     */
    public KbAsyncTask create(String taskType, String resourceType, Long resourceId, Long kbId,
                              List<Long> docIds, int total) {
        String normalizedType = normalizeResourceType(resourceType, resourceId, taskType);
        KbAsyncTask task = new KbAsyncTask();
        task.setTaskId(UUID.randomUUID().toString().replace("-", ""));
        task.setTaskType(taskType);
        task.setKbId(kbId);
        task.setDocIds(serializeDocIds(docIds));
        task.setResourceType(normalizedType);
        task.setResourceId(normalizedType == null ? null : resourceId);
        task.setStatus(AsyncTaskStatus.PENDING);
        task.setTotalCount(Math.max(0, total));
        task.setProcessedCount(0);
        task.setFailedCount(0);
        task.setProgressPercent(0);
        task.setCreateBy(currentUsername());
        task.setCreateTime(LocalDateTime.now());
        task.setExpireTime(task.getCreateTime().plusDays(properties.effectiveExpireDays()));
        taskMapper.insert(task);
        log.info("【P2-26】异步任务已创建 | taskId={} | type={} | 资源={}:{} | kbId={} | 总条目={} | 创建人={}",
                task.getTaskId(), taskType, normalizedType, task.getResourceId(), kbId,
                task.getTotalCount(), task.getCreateBy());
        return task;
    }

    /**
     * 【P2-28】统一封装：创建任务 + 绑定资源 + 进入 RUNNING（抢执行锁）。
     *
     * <p>等价于需求里的 {@code AsyncTaskManager.startRun(...)} 重载：业务方一行调用即可完成
     * "登记 + 绑定资源 + 起跑"，返回句柄用于后续上报进度、检查取消与结束回写。</p>
     *
     * @param taskType     任务类型
     * @param resourceType 资源类型（KB/DOC/VECTOR_DL；null=全局任务）
     * @param resourceId   资源ID
     * @param kbId         关联知识库ID（可空）
     * @param docIds       关联文档ID列表（可空）
     * @param total        总条目数
     * @return 任务句柄（任务ID + 执行锁令牌）
     */
    public AsyncTaskHandle startRun(String taskType, String resourceType, Long resourceId, Long kbId,
                                    List<Long> docIds, int total) {
        KbAsyncTask task = create(taskType, resourceType, resourceId, kbId, docIds, total);
        String token = startRun(task.getTaskId()).orElse(null);
        return new AsyncTaskHandle(task.getTaskId(), token);
    }

    /**
     * 【P2-29】写入任务上下文（当前用于向量死信批量子类型 RETRY/ARCHIVE/REMOVE）。
     *
     * <p>本阶段约束是"无数据库变更"，因此复用既有的 {@code doc_ids} 文本列承载一个 JSON 对象；
     * 详情接口做**宽松解析**：JSON 数组 → docIds，JSON 对象 → 子类型等上下文，
     * 因此老的数组写法完全兼容、不影响任何既有任务。</p>
     *
     * @param taskId  任务ID
     * @param payload 上下文 JSON（调用方序列化）
     */
    public void attachContext(String taskId, String payload) {
        if (taskId == null || payload == null || payload.isBlank()) {
            return;
        }
        taskMapper.updateContext(taskId, payload);
    }

    /**
     * 【P2-28】任务句柄：创建/起跑后的返回值。
     *
     * @param taskId    任务ID
     * @param lockToken 执行锁令牌（null 表示未抢到锁：本次不执行，但任务记录已存在）
     */
    public record AsyncTaskHandle(String taskId, String lockToken) {

        /**
         * 是否真正抢到了执行锁。
         *
         * @return true=可以执行
         */
        public boolean locked() {
            return lockToken != null;
        }
    }

    /**
     * 【P2-28】校验并归一化资源绑定：类型非法或缺少 ID 时视为全局任务。
     *
     * @param resourceType 资源类型
     * @param resourceId   资源ID
     * @param taskType     任务类型（仅用于日志）
     * @return 归一化后的资源类型（null=全局）
     */
    private String normalizeResourceType(String resourceType, Long resourceId, String taskType) {
        if (resourceType == null || resourceType.isBlank() || resourceId == null) {
            return null;
        }
        if (!AsyncTaskResourceType.all().contains(resourceType)) {
            log.warn("【P2-28】未知资源类型，按全局任务处理 | taskType={} | resourceType={}", taskType, resourceType);
            return null;
        }
        return resourceType;
    }

    /**
     * 开始执行：抢任务执行锁并置为 RUNNING。
     *
     * @param taskId 任务ID
     * @return 持锁令牌；抢不到锁（已有实例在跑 / Redis 异常）返回空，调用方应跳过执行
     */
    public Optional<String> startRun(String taskId) {
        Optional<String> token = lockStore.tryLockRun(taskId, Duration.ofMinutes(30));
        if (token.isEmpty()) {
            log.warn("【P2-26】异步任务执行锁被占用，跳过本次执行 | taskId={}", taskId);
            return Optional.empty();
        }
        KbAsyncTask task = taskMapper.selectById(taskId);
        if (task != null && AsyncTaskStatus.cancellable(task.getStatus())) {
            taskMapper.updateProgress(taskId, task.getProcessedCount(), task.getFailedCount(), 0);
        }
        return token;
    }

    /**
     * 释放任务执行锁（业务执行结束时调用；不改变任务状态）。
     *
     * @param taskId 任务ID
     * @param token  持锁令牌
     */
    public void finishRun(String taskId, String token) {
        lockStore.releaseRunLock(taskId, token);
    }

    /**
     * 上报进度（幂等：终态任务不会被覆盖）。
     *
     * @param taskId  任务ID
     * @param processed 已完成条目数
     * @param failed    失败条目数
     * @return 是否更新成功（false=任务不存在或已终态）
     */
    public boolean reportProgress(String taskId, int processed, int failed) {
        KbAsyncTask task = taskMapper.selectById(taskId);
        if (task == null) {
            return false;
        }
        int percent = percentOf(processed, task.getTotalCount());
        int rows = taskMapper.updateProgress(taskId, Math.max(0, processed), Math.max(0, failed), percent);
        return rows > 0;
    }

    /**
     * 标记任务成功结束。
     *
     * @param taskId    任务ID
     * @param processed 已完成条目数
     * @param failed    失败条目数（&gt;0 时按业务口径记 FAILED）
     * @param summary   结果摘要（写入 errorSummary 字段，前端在"失败明细"里展示）
     * @return 是否更新成功
     */
    public boolean markFinished(String taskId, int processed, int failed, String summary) {
        String status = failed > 0 ? AsyncTaskStatus.FAILED : AsyncTaskStatus.SUCCESS;
        return finish(taskId, status, processed, failed, summary);
    }

    /**
     * 标记任务异常失败（保留异常摘要）。
     *
     * @param taskId    任务ID
     * @param processed 已完成条目数
     * @param failed    失败条目数
     * @param error     异常（可空）
     * @return 是否更新成功
     */
    public boolean markFailed(String taskId, int processed, int failed, Throwable error) {
        return finish(taskId, AsyncTaskStatus.FAILED, processed, failed, summarize(error));
    }

    /**
     * 取消任务（幂等）。
     *
     * <p>语义：未结束任务 → 置 CANCELLED 并返回该任务；已是 CANCELLED → 直接返回（幂等，不报错）；
     * 已 SUCCESS/FAILED → 抛业务异常（终态不可取消，避免"看起来取消了其实早就跑完了"的误解）。</p>
     *
     * @param taskId 任务ID
     * @return 取消后的任务
     */
    @Transactional
    public KbAsyncTask cancel(String taskId) {
        // 【P2-28】取消同样要求对该任务绑定的资源有权限（否则知识库管理员能取消别的库的任务）
        KbAsyncTask task = requireViewable(taskId);
        if (AsyncTaskStatus.CANCELLED.equals(task.getStatus())) {
            log.info("【P2-26】任务已是取消状态，取消操作幂等返回 | taskId={}", taskId);
            return task;
        }
        if (AsyncTaskStatus.isTerminal(task.getStatus())) {
            throw new BusinessException(ResultCode.PARAM_ERROR,
                    "任务已结束（" + task.getStatus() + "），无法取消");
        }
        int rows = taskMapper.cancel(taskId, LocalDateTime.now());
        if (rows == 0) {
            // 并发场景：此刻已被其他请求/执行方置为终态
            KbAsyncTask latest = requireTask(taskId);
            if (AsyncTaskStatus.CANCELLED.equals(latest.getStatus())) {
                return latest;
            }
            throw new BusinessException(ResultCode.PARAM_ERROR,
                    "任务已结束（" + latest.getStatus() + "），无法取消");
        }
        log.info("【P2-26】异步任务已取消 | taskId={} | type={} | 创建人={}",
                taskId, task.getTaskType(), task.getCreateBy());
        return requireTask(taskId);
    }

    /**
     * 任务是否已被取消（业务执行循环每轮调用，用于尽早停止）。
     *
     * @param taskId 任务ID
     * @return true=已取消或任务不存在
     */
    public boolean isCancelled(String taskId) {
        KbAsyncTask task = taskMapper.selectById(taskId);
        return task == null || AsyncTaskStatus.CANCELLED.equals(task.getStatus());
    }

    /**
     * 按 ID 取任务，不存在抛 30004。
     *
     * @param taskId 任务ID
     * @return 任务实体
     */
    public KbAsyncTask requireTask(String taskId) {
        KbAsyncTask task = taskId == null ? null : taskMapper.selectById(taskId);
        if (task == null) {
            throw new BusinessException(ResultCode.ASYNC_TASK_NOT_FOUND, "异步任务不存在或已被清理：" + taskId);
        }
        return task;
    }

    // ------------------------------------------------------------------
    // 【P2-28】资源可见性（数据权限）
    // ------------------------------------------------------------------

    /**
     * 校验当前用户是否可以查看该任务，越权抛 30018 并写审计。
     *
     * <p>规则：</p>
     * <ol>
     *     <li><b>全局任务</b>（未绑定资源，含 P2-26/P2-27 的历史任务）→ 仅管理员可查看；</li>
     *     <li><b>KB / VECTOR_DL</b> → 当前用户对该知识库有读权限才可见；</li>
     *     <li><b>DOC</b> → 按任务上记录的 {@code kb_id} 判权（批量文档任务可能跨库，跨库时 kb_id 为空 → 视为全局）；</li>
     *     <li>管理员（ROLE_ADMIN）全部可见。</li>
     * </ol>
     *
     * <p>注意：本方法只用于<b>用户查询任务</b>的入口；任务后台执行阶段不做权限校验
     * （执行以系统身份运行），因此不影响任何任务执行逻辑。</p>
     *
     * @param taskId 任务ID
     * @return 任务实体（可见时）
     */
    public KbAsyncTask requireViewable(String taskId) {
        KbAsyncTask task = requireTask(taskId);
        if (canView(task)) {
            return task;
        }
        log.warn("【P2-28】异步任务越权访问被拦截 | taskId={} | resourceType={} | resourceId={} | kbId={} | 访问人={}",
                taskId, task.getResourceType(), task.getResourceId(), task.getKbId(), currentUsername());
        throw new BusinessException(ResultCode.ASYNC_TASK_ACCESS_DENIED);
    }

    /**
     * 当前用户是否可见该任务（不抛异常，供列表过滤等内部使用）。
     *
     * @param task 任务实体
     * @return true=可见
     */
    public boolean canView(KbAsyncTask task) {
        LoginUser loginUser = SecurityUtils.getLoginUserOrNull();
        if (loginUser == null) {
            return false;
        }
        if (isAdmin(loginUser)) {
            return true;
        }
        if (task == null) {
            return false;
        }
        // 全局任务（含历史任务）：非管理员不可见
        if (task.getResourceType() == null || task.getResourceId() == null) {
            return false;
        }
        Long kbIdForAuth = AsyncTaskResourceType.DOC.equals(task.getResourceType())
                ? task.getKbId() : task.getResourceId();
        if (kbIdForAuth == null) {
            return false;
        }
        return kbMembershipService.canRead(loginUser.getUserId(), kbIdForAuth);
    }

    /**
     * 是否为管理员（ROLE_ADMIN）。
     *
     * @param loginUser 登录用户
     * @return true=管理员
     */
    private boolean isAdmin(LoginUser loginUser) {
        return loginUser.getRoleCodes() != null && loginUser.getRoleCodes().contains("ROLE_ADMIN");
    }

    // ------------------------------------------------------------------
    // 查询
    // ------------------------------------------------------------------

    /**
     * 分页查询任务列表（多条件筛选）。
     *
     * @param taskType  任务类型（可空）
     * @param status    状态（可空）
     * @param createBy  创建人（可空）
     * @param startTime 创建时间起（可空）
     * @param endTime   创建时间止（可空）
     * @param current   页码（从 1 开始）
     * @param size      每页条数（上限 100）
     * @return 分页结果
     */
    public PageResult<AsyncTaskResponse> page(String taskType, String status, String createBy,
                                              String resourceType,
                                              LocalDateTime startTime, LocalDateTime endTime,
                                              long current, long size) {
        validateQuery(taskType, status);
        validateResourceQuery(resourceType);
        long pageNo = Math.max(1L, current);
        long pageSize = Math.min(100L, Math.max(1L, size));
        // 【P2-28】列表同样做数据权限过滤：管理员看全部；非管理员只看"绑定资源在自己可见范围内"的任务
        // （全局任务与历史无绑定任务对非管理员不可见）。过滤下推到 SQL，保证分页与总数一致。
        LoginUser loginUser = SecurityUtils.getLoginUserOrNull();
        boolean adminView = loginUser != null && isAdmin(loginUser);
        List<Long> accessibleKbIds = adminView || loginUser == null
                ? null : kbMembershipService.listAccessibleKbIds(loginUser.getUserId());
        if (!adminView && (accessibleKbIds == null || accessibleKbIds.isEmpty())) {
            // 非管理员且没有任何可见知识库 → 直接返回空页（避免 SQL IN () 语法问题）
            return new PageResult<>(List.of(), 0L, pageNo, pageSize);
        }
        long total = taskMapper.countTasks(taskType, status, resourceType, createBy, startTime, endTime,
                adminView, accessibleKbIds);
        List<AsyncTaskResponse> records = taskMapper
                .pageTasks(taskType, status, resourceType, createBy, startTime, endTime,
                        adminView, accessibleKbIds, (pageNo - 1) * pageSize, pageSize)
                .stream().map(AsyncTaskResponse::of).toList();
        return new PageResult<>(records, total, pageNo, pageSize);
    }

    /**
     * 任务详情（含关联文档列表与失败明细）。
     *
     * @param taskId 任务ID
     * @return 详情
     */
    public AsyncTaskDetailResponse detail(String taskId) {
        // 【P2-28】先按任务绑定的资源做数据权限校验，再返回详情（越权直接 30018，由 Controller 写拒绝审计）
        KbAsyncTask task = requireViewable(taskId);
        return AsyncTaskDetailResponse.of(task, objectMapper, AsyncTaskStatus.cancellable(task.getStatus()));
    }

    // ------------------------------------------------------------------
    // 过期清理
    // ------------------------------------------------------------------

    /**
     * 定时清理过期任务记录（默认每天 02:30；默认保留 30 天）。
     *
     * <p>只删记录，不影响任何业务数据；加 Redis 锁保证多实例互斥。</p>
     */
    @Scheduled(cron = "${kb.async-task.clean-cron:0 30 2 * * ?}")
    public void scheduledCleanExpired() {
        if (!properties.isCleanEnabled()) {
            log.info("【P2-26】异步任务过期清理已关闭（kb.async-task.clean-enabled=false）");
            return;
        }
        int deleted = cleanExpired();
        log.info("【P2-26】异步任务过期清理完成 | 删除 {} 条", deleted);
    }

    /**
     * 执行一次过期清理（手动/定时共用）。
     *
     * @return 删除的记录数（未抢到锁返回 0）
     */
    public int cleanExpired() {
        Optional<String> token = lockStore.tryLockClean(Duration.ofMillis(Math.max(1000L, properties.getLockTtl())));
        if (token.isEmpty()) {
            log.info("【P2-26】异步任务过期清理未抢到锁，跳过本次");
            return 0;
        }
        LocalDateTime before = LocalDateTime.now().minusDays(properties.effectiveExpireDays());
        int deleted = 0;
        try {
            for (int round = 0; round < CLEAN_MAX_ROUNDS; round++) {
                int rows = taskMapper.deleteExpired(before, Math.max(1, properties.getCleanBatchSize()));
                deleted += rows;
                if (rows < Math.max(1, properties.getCleanBatchSize())) {
                    break;
                }
            }
        } finally {
            lockStore.releaseCleanLock(token.get());
        }
        return deleted;
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    private boolean finish(String taskId, String status, int processed, int failed, String summary) {
        KbAsyncTask task = taskMapper.selectById(taskId);
        if (task == null) {
            log.warn("【P2-26】任务不存在，跳过状态更新 | taskId={}", taskId);
            return false;
        }
        if (AsyncTaskStatus.CANCELLED.equals(task.getStatus())) {
            // 已取消的任务不再被"成功/失败"覆盖，保持取消语义
            log.info("【P2-26】任务已取消，忽略本次终态更新 | taskId={} | 目标状态={}", taskId, status);
            return false;
        }
        int percent = AsyncTaskStatus.SUCCESS.equals(status) || AsyncTaskStatus.FAILED.equals(status)
                ? percentOf(processed, task.getTotalCount()) : task.getProgressPercent();
        int rows = taskMapper.finish(taskId, status, Math.max(0, processed), Math.max(0, failed),
                percent, truncate(summary), LocalDateTime.now());
        if (rows > 0) {
            log.info("【P2-26】异步任务结束 | taskId={} | status={} | 完成={}/{} | 失败={}",
                    taskId, status, processed, task.getTotalCount(), failed);
            // 【P2-27】失败告警：状态流转逻辑不变，只在"已判定失败"之后补一条站内消息通知创建人
            if (AsyncTaskStatus.FAILED.equals(status)) {
                KbAsyncTask latest = taskMapper.selectById(taskId);
                if (latest != null) {
                    latest.setProcessedCount(Math.max(0, processed));
                    latest.setFailedCount(Math.max(0, failed));
                    latest.setErrorSummary(truncate(summary));
                    messageService.notifyTaskFailed(latest);
                }
            }
        }
        return rows > 0;
    }

    /**
     * 计算进度百分比（总数 0 时按 100 处理：没有条目即"已完成"）。
     *
     * @param processed 已完成
     * @param total     总数
     * @return 0~100
     */
    private int percentOf(int processed, Integer total) {
        int t = total == null ? 0 : total;
        if (t <= 0) {
            return 100;
        }
        int percent = (int) Math.round(processed * 100.0 / t);
        return Math.max(0, Math.min(100, percent));
    }

    /**
     * 【P2-28】资源类型筛选参数校验（GLOBAL 表示未绑定资源的全局任务）。
     *
     * @param resourceType 资源类型
     */
    private void validateResourceQuery(String resourceType) {
        if (resourceType != null && !resourceType.isBlank()
                && !"GLOBAL".equals(resourceType)
                && !AsyncTaskResourceType.all().contains(resourceType)) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "不支持的资源类型：" + resourceType);
        }
    }

    private void validateQuery(String taskType, String status) {
        if (taskType != null && !taskType.isBlank() && !AsyncTaskType.all().contains(taskType)) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "不支持的任务类型：" + taskType);
        }
        if (status != null && !status.isBlank() && !AsyncTaskStatus.all().contains(status)) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "不支持的任务状态：" + status);
        }
    }

    private String serializeDocIds(List<Long> docIds) {
        if (docIds == null || docIds.isEmpty()) {
            return null;
        }
        List<Long> limited = docIds.size() > DOC_IDS_MAX ? docIds.subList(0, DOC_IDS_MAX) : docIds;
        try {
            return objectMapper.writeValueAsString(limited);
        } catch (Exception ex) {
            log.warn("任务关联文档列表序列化失败（忽略） | 原因={}", ex.getMessage());
            return null;
        }
    }

    private String summarize(Throwable error) {
        if (error == null) {
            return null;
        }
        String message = error.getClass().getSimpleName() + ": " + error.getMessage();
        StackTraceElement[] stack = error.getStackTrace();
        if (stack != null && stack.length > 0) {
            message = message + " @ " + stack[0];
        }
        return truncate(message);
    }

    private String truncate(String text) {
        if (text == null) {
            return null;
        }
        return text.length() <= ERROR_SUMMARY_MAX ? text : text.substring(0, ERROR_SUMMARY_MAX) + "…";
    }

    /**
     * 当前登录用户名（无登录态时返回 null，例如系统自身触发的任务）。
     *
     * @return 用户名或 null
     */
    private String currentUsername() {
        LoginUser loginUser = SecurityUtils.getLoginUserOrNull();
        return loginUser == null ? null : loginUser.getUsername();
    }
}
