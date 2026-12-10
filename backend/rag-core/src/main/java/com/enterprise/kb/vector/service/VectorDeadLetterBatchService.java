package com.enterprise.kb.vector.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.vector.config.VectorDeadLetterBatchProperties;
import com.enterprise.kb.vector.dto.ManualRetryResult;
import com.enterprise.kb.vector.dto.VectorDeadLetterBatchTask;
import com.enterprise.kb.vector.entity.VectorDeleteDeadLetter;
import com.enterprise.kb.vector.mapper.VectorDeleteDeadLetterMapper;
import com.enterprise.kb.vector.store.VectorDeadLetterBatchTaskStore;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import com.enterprise.kb.common.trace.TraceContext;

/**
 * 【P2-10】向量删除死信批量操作服务。
 *
 * <p><b>为什么需要它</b>：P2-03 只支持单条人工重试；当 Milvus 长时间异常后，死信会成批堆积，
 * 运维逐条点击效率极低。本服务提供批量重试 / 批量归档 / 批量物理删除三种操作。</p>
 *
 * <p><b>行为与单条保持一致</b>：批量重试逐条调用
 * {@link VectorDeadLetterAdminService#executeRetry(VectorDeleteDeadLetter)}
 * （内部复用 {@link VectorDeleteService#deleteWithRetry}），因此状态回写、失败保留归档、埋点计数
 * 与 P2-03 单条重试<b>完全相同</b>。</p>
 *
 * <p><b>保护机制</b></p>
 * <ul>
 *     <li>单次条数上限（默认 50，可配）：超限直接 10001 拒绝，避免一次提交上万条压垮服务；</li>
 *     <li>异步执行：接口立即返回 taskId，避免长请求占用 HTTP 连接；</li>
 *     <li>任务持久化：进度与明细写入 Redis（键 {@code vector:dl:batch:task:{taskId}}，默认 7 天过期），
 *         前端可轮询 {@code /batch/status/{taskId}} 获取进度；</li>
 *     <li>幂等：同一任务内 ID 去重；归档操作对"已归档"记录直接跳过（可重复执行）；</li>
 *     <li>异常隔离：单条失败只记录该条错误信息，任务继续执行剩余条目。</li>
 * </ul>
 *
 * <p><b>批量物理删除</b>：{@code kb_vector_delete_dl} 无逻辑删除列，删除即物理删除；
 * 该操作不可逆，因此使用独立权限码 {@code vector:dl:batch}（仅授予管理员）+ 前端二次确认。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VectorDeadLetterBatchService {

    private final VectorDeleteDeadLetterMapper deadLetterMapper;

    /** 复用 P2-03 单条重试逻辑（保证单条/批量行为一致） */
    private final VectorDeadLetterAdminService adminService;

    private final VectorDeadLetterBatchTaskStore taskStore;

    private final VectorDeadLetterBatchProperties properties;

    /** 每处理多少条持久化一次进度（减少 Redis 写入） */
    private static final int PERSIST_INTERVAL = 10;

    private ExecutorService executor;

    @PostConstruct
    public void init() {
        if (executor != null && !executor.isShutdown()) {
            executor.shutdownNow();
        }
        executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "dl-batch-task");
            thread.setDaemon(true);
            return thread;
        });
        log.info("死信批量操作服务已就绪 | 单次上限={} | 任务保留={}天",
                properties.getMaxSize(), properties.getTaskTtlDays());
    }

    @PreDestroy
    void shutdown() {
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    // ------------------------------------------------------------------
    // 对外能力
    // ------------------------------------------------------------------

    /**
     * 批量重试（异步；仅归档状态会被执行，其余如实返回跳过原因）。
     *
     * @param ids 死信ID列表
     * @return 任务快照（含 taskId）
     */
    public VectorDeadLetterBatchTask startRetry(List<Long> ids) {
        return start(VectorDeadLetterBatchTask.TYPE_RETRY, ids);
    }

    /**
     * 【P2-29】批量重试（可传入取消信号，供异步任务中心软取消）。
     *
     * <p>取消策略：每处理完一条检查一次信号，为真则停止后续批次；
     * <b>已完成的条目不回滚</b>（与需求风险边界一致）。</p>
     *
     * @param ids          死信ID列表
     * @param cancelSignal 取消信号（可空：永不取消）
     * @return 任务快照（含 taskId）
     */
    public VectorDeadLetterBatchTask startRetry(List<Long> ids, BooleanSupplier cancelSignal) {
        return start(VectorDeadLetterBatchTask.TYPE_RETRY, ids, cancelSignal);
    }

    /**
     * 批量归档（异步；幂等，已归档记录跳过）。
     *
     * @param ids 死信ID列表
     * @return 任务快照（含 taskId）
     */
    public VectorDeadLetterBatchTask startArchive(List<Long> ids) {
        return start(VectorDeadLetterBatchTask.TYPE_ARCHIVE, ids);
    }

    /**
     * 【P2-29】批量归档（可传入取消信号）。
     *
     * @param ids          死信ID列表
     * @param cancelSignal 取消信号（可空）
     * @return 任务快照
     */
    public VectorDeadLetterBatchTask startArchive(List<Long> ids, BooleanSupplier cancelSignal) {
        return start(VectorDeadLetterBatchTask.TYPE_ARCHIVE, ids, cancelSignal);
    }

    /**
     * 批量物理删除（异步；不可逆）。
     *
     * @param ids 死信ID列表
     * @return 任务快照（含 taskId）
     */
    public VectorDeadLetterBatchTask startRemove(List<Long> ids) {
        return start(VectorDeadLetterBatchTask.TYPE_REMOVE, ids);
    }

    /**
     * 【P2-29】批量物理删除（可传入取消信号）。
     *
     * @param ids          死信ID列表
     * @param cancelSignal 取消信号（可空）
     * @return 任务快照
     */
    public VectorDeadLetterBatchTask startRemove(List<Long> ids, BooleanSupplier cancelSignal) {
        return start(VectorDeadLetterBatchTask.TYPE_REMOVE, ids, cancelSignal);
    }

    /**
     * 查询批量任务进度。
     *
     * @param taskId 任务ID
     * @return 任务快照
     */
    public VectorDeadLetterBatchTask status(String taskId) {
        return taskStore.find(taskId)
                .orElseThrow(() -> new BusinessException(ResultCode.RESOURCE_NOT_FOUND,
                        "批量任务不存在或已过期（保留 " + properties.getTaskTtlDays() + " 天）：taskId=" + taskId));
    }

    // ------------------------------------------------------------------
    // 任务编排
    // ------------------------------------------------------------------

    private VectorDeadLetterBatchTask start(String type, List<Long> ids) {
        return start(type, ids, null);
    }

    /**
     * 【P2-29】创建并异步执行批量任务（支持取消信号）。
     *
     * @param type         任务类型
     * @param ids          死信ID列表
     * @param cancelSignal 取消信号（可空）
     * @return 任务快照
     */
    private VectorDeadLetterBatchTask start(String type, List<Long> ids, BooleanSupplier cancelSignal) {
        List<Long> distinctIds = normalize(ids);

        VectorDeadLetterBatchTask task = new VectorDeadLetterBatchTask();
        task.setTaskId(UUID.randomUUID().toString().replace("-", ""));
        task.setType(type);
        task.setStatus(VectorDeadLetterBatchTask.STATUS_RUNNING);
        task.setTotal(distinctIds.size());
        task.setStartTime(LocalDateTime.now());
        task.setMessage("任务已创建，正在异步执行");
        taskStore.save(task);

        executor.submit(TraceContext.wrap(() -> run(task, distinctIds, cancelSignal)));
        log.info("【P2-10】批量任务已创建 | taskId={} | type={} | 条数={}", task.getTaskId(), type, distinctIds.size());
        return task;
    }

    /**
     * 校验并去重入参。
     *
     * @param ids 原始ID列表
     * @return 去重后的ID列表
     */
    private List<Long> normalize(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "请至少选择一条死信");
        }
        List<Long> distinctIds = ids.stream().filter(Objects::nonNull).distinct().toList();
        if (distinctIds.isEmpty()) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "请至少选择一条死信");
        }
        int max = Math.max(1, properties.getMaxSize());
        if (distinctIds.size() > max) {
            // 超限保护：直接拒绝，不静默截断（让调用方知道自己的请求没被完整执行）
            throw new BusinessException(ResultCode.PARAM_ERROR,
                    "单次批量操作最多 " + max + " 条，当前提交 " + distinctIds.size() + " 条");
        }
        return distinctIds;
    }

    private void run(VectorDeadLetterBatchTask task, List<Long> ids, BooleanSupplier cancelSignal) {
        boolean cancelled = false;
        for (Long id : ids) {
            // 【P2-29】软取消：每条之间检查一次信号（已完成的条目不回滚，仅停止后续批次）
            if (cancelSignal != null && cancelSignal.getAsBoolean()) {
                cancelled = true;
                log.info("【P2-29】批量任务收到取消信号，停止后续批次 | taskId={} | 已处理={}",
                        task.getTaskId(), task.getProcessed());
                break;
            }
            try {
                switch (task.getType()) {
                    case VectorDeadLetterBatchTask.TYPE_RETRY -> retryOne(id, task);
                    case VectorDeadLetterBatchTask.TYPE_ARCHIVE -> archiveOne(id, task);
                    case VectorDeadLetterBatchTask.TYPE_REMOVE -> removeOne(id, task);
                    default -> throw new IllegalStateException("未知批量任务类型：" + task.getType());
                }
            } catch (Exception ex) {
                // 异常隔离：单条失败只记录原因，继续执行剩余条目
                task.setFailed(task.getFailed() + 1);
                addResult(task, id, null, true, false, "执行异常：" + ex.getMessage());
                log.error("【P2-10】批量任务单条执行异常 | taskId={} | 死信ID={}", task.getTaskId(), id, ex);
            }
            task.setProcessed(task.getProcessed() + 1);
            if (task.getProcessed() % PERSIST_INTERVAL == 0) {
                taskStore.save(task);
            }
        }
        task.setStatus(VectorDeadLetterBatchTask.STATUS_COMPLETED);
        task.setEndTime(LocalDateTime.now());
        task.setMessage(cancelled
                ? String.format("%s 已取消：总数=%s | 已处理=%s | 成功=%s | 失败=%s | 跳过=%s",
                        typeText(task.getType()), task.getTotal(), task.getProcessed(),
                        task.getSuccess(), task.getFailed(), task.getSkipped())
                : String.format("%s 完成：总数=%s | 成功=%s | 失败=%s | 跳过=%s",
                        typeText(task.getType()), task.getTotal(), task.getSuccess(),
                        task.getFailed(), task.getSkipped()));
        taskStore.save(task);
        log.info("【P2-10】批量任务结束 | taskId={} | {}", task.getTaskId(), task.getMessage());
    }

    /** 批量重试单条：复用 P2-03 单条重试逻辑 */
    private void retryOne(Long id, VectorDeadLetterBatchTask task) {
        VectorDeleteDeadLetter record = deadLetterMapper.selectById(id);
        if (record == null) {
            task.setSkipped(task.getSkipped() + 1);
            addResult(task, id, null, false, false, "死信不存在，已跳过");
            return;
        }
        if (!Objects.equals(record.getStatus(), VectorDeleteDeadLetter.STATUS_ARCHIVED)) {
            task.setSkipped(task.getSkipped() + 1);
            addResult(task, id, record.getDocId(), false, false,
                    "非归档状态(" + record.getStatus() + ")，已跳过");
            return;
        }
        ManualRetryResult result = adminService.executeRetry(record);
        if (result.isSuccess()) {
            task.setSuccess(task.getSuccess() + 1);
        } else {
            task.setFailed(task.getFailed() + 1);
        }
        addResult(task, id, record.getDocId(), true, result.isSuccess(), result.getMessage());
    }

    /** 批量归档单条：幂等，已归档跳过 */
    private void archiveOne(Long id, VectorDeadLetterBatchTask task) {
        VectorDeleteDeadLetter record = deadLetterMapper.selectById(id);
        if (record == null) {
            task.setSkipped(task.getSkipped() + 1);
            addResult(task, id, null, false, false, "死信不存在，已跳过");
            return;
        }
        if (Objects.equals(record.getStatus(), VectorDeleteDeadLetter.STATUS_ARCHIVED)) {
            task.setSkipped(task.getSkipped() + 1);
            addResult(task, id, record.getDocId(), false, false, "已是归档状态，已跳过（幂等）");
            return;
        }
        int rows = deadLetterMapper.update(null, Wrappers.<VectorDeleteDeadLetter>lambdaUpdate()
                .eq(VectorDeleteDeadLetter::getId, id)
                .ne(VectorDeleteDeadLetter::getStatus, VectorDeleteDeadLetter.STATUS_ARCHIVED)
                .set(VectorDeleteDeadLetter::getStatus, VectorDeleteDeadLetter.STATUS_ARCHIVED));
        if (rows > 0) {
            task.setSuccess(task.getSuccess() + 1);
            addResult(task, id, record.getDocId(), true, true,
                    "已归档（原状态=" + record.getStatus() + "）");
        } else {
            task.setSkipped(task.getSkipped() + 1);
            addResult(task, id, record.getDocId(), false, false, "状态已变化，已跳过（幂等）");
        }
    }

    /** 批量物理删除单条：不可逆 */
    private void removeOne(Long id, VectorDeadLetterBatchTask task) {
        VectorDeleteDeadLetter record = deadLetterMapper.selectById(id);
        if (record == null) {
            task.setSkipped(task.getSkipped() + 1);
            addResult(task, id, null, false, false, "记录已不存在，已跳过");
            return;
        }
        int rows = deadLetterMapper.deleteById(id);
        if (rows > 0) {
            task.setSuccess(task.getSuccess() + 1);
            addResult(task, id, record.getDocId(), true, true, "死信记录已物理删除");
        } else {
            task.setFailed(task.getFailed() + 1);
            addResult(task, id, record.getDocId(), true, false, "删除失败（影响行数为 0）");
        }
    }

    /** 追加一条明细（受 resultLimit 限制，避免任务 JSON 过大） */
    private void addResult(VectorDeadLetterBatchTask task, Long id, Long docId,
                           boolean executed, boolean success, String message) {
        int limit = Math.max(1, properties.getResultLimit());
        if (task.getResults().size() < limit) {
            task.getResults().add(
                    new VectorDeadLetterBatchTask.BatchItemResult(id, docId, executed, success, message));
        } else if (task.getResults().size() == limit) {
            task.getResults().add(new VectorDeadLetterBatchTask.BatchItemResult(
                    null, null, false, false, "明细已超过 " + limit + " 条，后续明细不再记录"));
        }
    }

    private String typeText(String type) {
        return switch (type) {
            case VectorDeadLetterBatchTask.TYPE_RETRY -> "批量重试";
            case VectorDeadLetterBatchTask.TYPE_ARCHIVE -> "批量归档";
            case VectorDeadLetterBatchTask.TYPE_REMOVE -> "批量删除";
            default -> "批量任务";
        };
    }
}
