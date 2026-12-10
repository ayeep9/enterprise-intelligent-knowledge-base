package com.enterprise.kb.vector.service;

import com.enterprise.kb.async.constant.AsyncTaskResourceType;
import com.enterprise.kb.async.constant.AsyncTaskType;
import com.enterprise.kb.async.service.AsyncTaskService;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.vector.config.VectorDeadLetterAsyncProperties;
import com.enterprise.kb.vector.dto.VectorDeadLetterBatchTask;
import com.enterprise.kb.vector.entity.VectorDeleteDeadLetter;
import com.enterprise.kb.vector.mapper.VectorDeleteDeadLetterMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import com.enterprise.kb.common.trace.TraceContext;

/**
 * 【P2-29】向量死信批量操作接入异步任务中心的**适配层**。
 *
 * <p><b>设计原则</b>：只做任务外层封装，<b>死信重试/归档/删除的底层逻辑零改动</b>——</p>
 * <ol>
 *     <li>调用 {@link AsyncTaskService#startRun} 创建并起跑统一任务记录，
 *         资源绑定 {@code VECTOR_DL + kbId}（同库批量时），从而自动获得 P2-28 的资源数据权限隔离；</li>
 *     <li>底层仍然调用原有 {@link VectorDeadLetterBatchService}（老 Redis 快照链路照旧工作），
 *         并传入"取消信号"让它在条目之间安全停止；</li>
 *     <li>本适配层起一个**镜像线程**轮询老任务快照：进度变化就上报到任务中心
 *         （老任务每 10 条持久化一次 → 天然是"每 10 条进度上报"），任务终态时回写成功/失败，
 *         失败会由 P2-27 的告警逻辑自动推送站内消息。</li>
 * </ol>
 *
 * <p><b>返回值</b>：仍返回老的任务快照 DTO（前端兼容），但额外带上 {@code asyncTaskId} 与提示语，
 * 前端可据此跳转到异步任务详情。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VectorDeadLetterAsyncTaskAdapter {

    /** 子类型：重试 */
    public static final String SUB_TYPE_RETRY = "RETRY";

    /** 子类型：归档 */
    public static final String SUB_TYPE_ARCHIVE = "ARCHIVE";

    /** 子类型：物理删除 */
    public static final String SUB_TYPE_REMOVE = "REMOVE";

    private final VectorDeadLetterBatchService batchService;

    private final VectorDeleteDeadLetterMapper deadLetterMapper;

    private final AsyncTaskService asyncTaskService;

    private final VectorDeadLetterAsyncProperties properties;

    private final ObjectMapper objectMapper;

    private ExecutorService mirrorExecutor;

    @PostConstruct
    public void init() {
        if (mirrorExecutor != null && !mirrorExecutor.isShutdown()) {
            mirrorExecutor.shutdownNow();
        }
        mirrorExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "dl-async-task-mirror");
            thread.setDaemon(true);
            return thread;
        });
        log.info("【P2-29】死信批量任务适配层已就绪 | 接入开关={} | 镜像间隔={}ms",
                properties.isUseAsyncTaskCenter(), properties.getMirrorIntervalMs());
    }

    @PreDestroy
    public void shutdown() {
        if (mirrorExecutor != null) {
            mirrorExecutor.shutdownNow();
        }
    }

    /**
     * 批量重试：接入任务中心。
     *
     * @param ids 死信ID列表
     * @return 任务快照（含 asyncTaskId）
     */
    public VectorDeadLetterBatchTask batchRetry(List<Long> ids) {
        return submit(SUB_TYPE_RETRY, ids);
    }

    /**
     * 批量归档：接入任务中心。
     *
     * @param ids 死信ID列表
     * @return 任务快照（含 asyncTaskId）
     */
    public VectorDeadLetterBatchTask batchArchive(List<Long> ids) {
        return submit(SUB_TYPE_ARCHIVE, ids);
    }

    /**
     * 批量物理删除：接入任务中心。
     *
     * @param ids 死信ID列表
     * @return 任务快照（含 asyncTaskId）
     */
    public VectorDeadLetterBatchTask batchRemove(List<Long> ids) {
        return submit(SUB_TYPE_REMOVE, ids);
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    /**
     * 提交流程：创建任务记录 → 起跑（抢执行锁）→ 调用老批量服务 → 镜像进度。
     *
     * @param subType 子类型（RETRY/ARCHIVE/REMOVE）
     * @param ids     死信ID列表
     * @return 老任务快照（含 asyncTaskId）
     */
    private VectorDeadLetterBatchTask submit(String subType, List<Long> ids) {
        List<Long> distinctIds = ids == null ? List.of()
                : ids.stream().filter(Objects::nonNull).distinct().toList();
        if (distinctIds.isEmpty()) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "请至少选择一条死信");
        }
        Long kbId = resolveKbId(distinctIds);

        // ① 统一任务记录：资源绑定 VECTOR_DL + kbId（跨库批量时 kbId 为空 → 全局任务，仅管理员可见）
        AsyncTaskService.AsyncTaskHandle handle = asyncTaskService.startRun(
                AsyncTaskType.VECTOR_DL_BATCH, AsyncTaskResourceType.VECTOR_DL, kbId, kbId,
                distinctIds, distinctIds.size());
        if (!handle.locked()) {
            // 没抢到执行锁：任务记录已存在（PENDING），如实告知未执行
            VectorDeadLetterBatchTask busy = new VectorDeadLetterBatchTask();
            busy.setTaskId(handle.taskId());
            busy.setType(subType);
            busy.setStatus(VectorDeadLetterBatchTask.STATUS_COMPLETED);
            busy.setTotal(distinctIds.size());
            busy.setMessage("已有同样的死信批量任务在执行（执行锁被占用），本次未执行；请在异步任务中心查看原任务");
            busy.setAsyncTaskId(handle.taskId());
            asyncTaskService.markFinished(handle.taskId(), 0, 0, busy.getMessage());
            return busy;
        }

        // ② 调用原有批量逻辑（底层零改动），并传入取消信号：任务中心取消后条目之间安全停止
        BooleanSupplier cancelSignal = () -> asyncTaskService.isCancelled(handle.taskId());
        VectorDeadLetterBatchTask legacy = switch (subType) {
            case SUB_TYPE_RETRY -> batchService.startRetry(distinctIds, cancelSignal);
            case SUB_TYPE_ARCHIVE -> batchService.startArchive(distinctIds, cancelSignal);
            case SUB_TYPE_REMOVE -> batchService.startRemove(distinctIds, cancelSignal);
            default -> throw new BusinessException(ResultCode.PARAM_ERROR, "不支持的死信批量子类型：" + subType);
        };

        // ③ 让任务中心的详情能展示"子类型"（无 DB 变更约束下，复用 doc_ids 承载上下文 JSON）
        asyncTaskService.attachContext(handle.taskId(), contextPayload(subType));

        // ④ 起镜像线程：把老快照的进度同步到任务中心
        String asyncTaskId = handle.taskId();
        String legacyTaskId = legacy.getTaskId();
        mirrorExecutor.submit(TraceContext.wrap(() -> mirror(asyncTaskId, legacyTaskId, subType,
                distinctIds.size(), handle.lockToken())));

        legacy.setAsyncTaskId(asyncTaskId);
        legacy.setMessage("任务已提交至后台异步任务中心（可在「异步任务管理」查看进度），老任务ID=" + legacyTaskId);
        log.info("【P2-29】死信批量任务已接入任务中心 | asyncTaskId={} | legacyTaskId={} | 子类型={} | 条数={} | kbId={}",
                asyncTaskId, legacyTaskId, subType, distinctIds.size(), kbId);
        return legacy;
    }

    /**
     * 镜像老任务进度到任务中心，直到终态（或超时/取消）。
     *
     * @param asyncTaskId  任务中心任务ID
     * @param legacyTaskId 老任务ID（Redis 快照）
     * @param subType      子类型
     * @param total        总条数
     * @param lockToken    执行锁令牌
     */
    private void mirror(String asyncTaskId, String legacyTaskId, String subType, int total, String lockToken) {
        long deadline = System.currentTimeMillis() + Math.max(1000L, properties.getMirrorTimeoutMs());
        int lastReported = -1;
        boolean cancelled = false;
        try {
            while (System.currentTimeMillis() < deadline) {
                VectorDeadLetterBatchTask snapshot;
                try {
                    snapshot = batchService.status(legacyTaskId);
                } catch (BusinessException ex) {
                    // 老快照过期/丢失：如实结束任务记录，避免一直挂在 RUNNING
                    asyncTaskService.markFailed(asyncTaskId, 0, 0,
                            new IllegalStateException("老任务快照不可用：" + ex.getMessage()));
                    return;
                }
                if (asyncTaskService.isCancelled(asyncTaskId)) {
                    cancelled = true;
                    log.info("【P2-29】任务中心已取消，镜像结束 | asyncTaskId={} | 已处理={}",
                            asyncTaskId, snapshot.getProcessed());
                    break;
                }
                if (snapshot.getProcessed() != lastReported) {
                    // 进度变化才上报：老快照每 10 条持久化一次 → 天然"每 10 条上报"
                    asyncTaskService.reportProgress(asyncTaskId, snapshot.getProcessed(), snapshot.getFailed());
                    lastReported = snapshot.getProcessed();
                }
                if (VectorDeadLetterBatchTask.STATUS_COMPLETED.equals(snapshot.getStatus())) {
                    asyncTaskService.markFinished(asyncTaskId, snapshot.getProcessed(), snapshot.getFailed(),
                            String.format("死信批量%s：总数=%s | 成功=%s | 失败=%s | 跳过=%s",
                                    subTypeText(subType), total, snapshot.getSuccess(),
                                    snapshot.getFailed(), snapshot.getSkipped()));
                    return;
                }
                Thread.sleep(Math.max(50L, properties.getMirrorIntervalMs()));
            }
            if (cancelled) {
                // 取消状态由任务中心自己维护（markFinished 对已取消任务不生效），这里只释放执行锁
                log.info("【P2-29】死信批量任务已取消 | asyncTaskId={}", asyncTaskId);
            } else {
                asyncTaskService.markFailed(asyncTaskId, lastReported < 0 ? 0 : lastReported, 0,
                        new IllegalStateException("等待老任务结束超时（" + properties.getMirrorTimeoutMs() + "ms）"));
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("【P2-29】镜像线程被中断 | asyncTaskId={}", asyncTaskId);
        } finally {
            asyncTaskService.finishRun(asyncTaskId, lockToken);
        }
    }

    /**
     * 推断任务关联的知识库：全部死信同库时返回该 kbId，跨库返回 null（全局任务）。
     *
     * @param ids 死信ID列表
     * @return kbId 或 null
     */
    private Long resolveKbId(List<Long> ids) {
        List<VectorDeleteDeadLetter> records = deadLetterMapper.selectBatchIds(ids);
        Long kbId = null;
        for (VectorDeleteDeadLetter record : records) {
            if (record.getKbId() == null) {
                return null;
            }
            if (kbId == null) {
                kbId = record.getKbId();
            } else if (!kbId.equals(record.getKbId())) {
                return null;
            }
        }
        return kbId;
    }

    /**
     * 任务上下文 JSON（复用 doc_ids 承载，无 DB 变更约束下的取舍）。
     *
     * @param subType 子类型
     * @return JSON 文本
     */
    private String contextPayload(String subType) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("subType", subType);
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception ex) {
            log.warn("死信批量任务上下文序列化失败（忽略） | 原因={}", ex.getMessage());
            return null;
        }
    }

    /**
     * 子类型中文名。
     *
     * @param subType 子类型
     * @return 中文名
     */
    public static String subTypeText(String subType) {
        if (subType == null) {
            return "";
        }
        return switch (subType) {
            case SUB_TYPE_RETRY -> "重试";
            case SUB_TYPE_ARCHIVE -> "归档";
            case SUB_TYPE_REMOVE -> "物理删除";
            default -> subType;
        };
    }
}
