package com.enterprise.kb.rag.vector;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.error.BizException;
import com.enterprise.kb.common.error.ErrorCode;
import com.enterprise.kb.document.entity.KbChunk;
import com.enterprise.kb.document.mapper.KbChunkMapper;
import com.enterprise.kb.knowledgebase.entity.KnowledgeBase;
import com.enterprise.kb.knowledgebase.mapper.KnowledgeBaseMapper;
import com.enterprise.kb.rag.entity.VectorRebuildJobItem;
import com.enterprise.kb.rag.entity.VectorRebuildJobRecord;
import com.enterprise.kb.rag.mapper.VectorRebuildJobItemMapper;
import com.enterprise.kb.rag.mapper.VectorRebuildJobMapper;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.vector.service.VectorizationWorker;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.tracing.Tracer;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * 【P5-03】向量重建任务账本服务：落库、进度回算、重启续跑。
 *
 * <p><b>为什么要有 watchdog 回算</b>：重向量化交给既有的 {@link VectorizationWorker} 异步执行，
 * 它不带回调。与其改造 worker（会牵连 P2 时期的向量化链路），不如让本服务每隔一段时间
 * 数一次"这批库里已完成向量化的切片数"——账本只关心任务级进度，不需要切片级精确回调。</p>
 *
 * <p><b>重启续跑</b>：{@code ApplicationReadyEvent} 时把 {@code INIT/RUNNING} 的任务重新置为
 * RUNNING 并按库重新提交异步向量化。切片本身已经是待处理状态，重复提交是幂等的
 * （worker 只取 {@code vector_status != DONE} 的切片）。</p>
 *
 * <p><b>不做无限重试</b>：任务失败就停在 FAILED，由人工看清原因后重新发起；
 * 只有"超时未完成"会被 watchdog 判失败，避免挂一个永远 RUNNING 的僵尸任务。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class VectorRebuildJobService {

    /** 日志前缀 */
    private static final String LOG_TAG = "【P5-03 REBUILD-JOB】";

    /** 单库单次重向量化上限（与 P5-02 口径一致） */
    private static final int REBUILD_BATCH_LIMIT = 2000;

    /** 任务超时：超过这个时长仍 RUNNING 判 FAILED（默认 30 分钟） */
    private static final Duration JOB_TIMEOUT = Duration.ofMinutes(30);

    /** 列表单页上限 */
    private static final long PAGE_SIZE_MAX = 100L;

    private final VectorRebuildJobMapper jobMapper;

    private final KbChunkMapper chunkMapper;

    private final VectorizationWorker vectorizationWorker;

    private final ObjectMapper objectMapper;

    @Autowired(required = false)
    private RagRetrievalMetrics metrics;

    @Autowired(required = false)
    private Tracer tracer;

    /** 【P5-04】子项 Mapper：用字段注入——P5-03 的单测按 4 参构造手工 new，改构造器会破坏存量用例。 */
    @Autowired(required = false)
    private VectorRebuildJobItemMapper itemMapper;

    /** 【P5-04】知识库 Mapper：只为子项取名称快照，取不到不影响任务本身。 */
    @Autowired(required = false)
    private KnowledgeBaseMapper knowledgeBaseMapper;

    /** 【P5-04】重触发与重建共用同一个高危开关（默认 false）。 */
    @Autowired(required = false)
    private com.enterprise.kb.rag.model.RagModelProperties modelProperties;

    public VectorRebuildJobService(VectorRebuildJobMapper jobMapper,
                                   KbChunkMapper chunkMapper,
                                   VectorizationWorker vectorizationWorker,
                                   ObjectMapper objectMapper) {
        this.jobMapper = jobMapper;
        this.chunkMapper = chunkMapper;
        this.vectorizationWorker = vectorizationWorker;
        this.objectMapper = objectMapper;
    }

    /**
     * 创建任务并落库（此时集合已按目标维度重建完毕，切片已标记待向量化）。
     *
     * @param jobId           任务ID
     * @param targetDimension 目标维度
     * @param kbIds           参与重建的知识库
     * @param chunkTotal      待向量化切片总数
     * @param triggerUser     触发人
     * @return 落库后的记录
     */
    public VectorRebuildJobRecord create(String jobId, int targetDimension, List<Long> kbIds,
                                         int chunkTotal, String triggerUser) {
        LocalDateTime now = LocalDateTime.now();
        VectorRebuildJobRecord record = new VectorRebuildJobRecord();
        record.setJobId(jobId);
        record.setTargetDimension(targetDimension);
        record.setStatus(VectorRebuildJobRecord.STATUS_RUNNING);
        record.setKnowledgeBaseIds(writeKbIds(kbIds));
        record.setChunkTotal(Math.max(0, chunkTotal));
        record.setChunkFinished(0);
        record.setTriggerUser(triggerUser);
        record.setConfirm(Boolean.TRUE);
        record.setCreateTime(now);
        record.setUpdateTime(now);
        try {
            jobMapper.insert(record);
            log.info("{}任务已落库 | jobId={} | 维度={} | 知识库={} | 切片={} | 触发人={}",
                    LOG_TAG, jobId, targetDimension, kbIds, chunkTotal, triggerUser);
        } catch (RuntimeException ex) {
            // 落库失败不阻断重建本身：集合已经重建了，任务账本缺失只影响追溯。
            log.error("{}任务落库失败（重建继续，仅影响进度追溯）| jobId={} | 原因={}",
                    LOG_TAG, jobId, ex.toString());
        }
        createItems(jobId, kbIds, now);
        return record;
    }

    /**
     * 查询单个任务。
     *
     * @param jobId 任务ID
     * @return 任务记录，不存在返回 null
     */
    public VectorRebuildJobRecord get(String jobId) {
        if (jobId == null || jobId.isBlank()) {
            return null;
        }
        return jobMapper.selectById(jobId.trim());
    }

    /**
     * 分页查询（按创建时间倒序）。
     *
     * @param current 页码（从 1 开始）
     * @param size    每页条数
     * @param status  状态过滤（可空）
     * @return 分页结果
     */
    public PageResult<Map<String, Object>> list(long current, long size, String status) {
        long pageNo = current < 1 ? 1L : current;
        long pageSize = size < 1 ? 10L : Math.min(size, PAGE_SIZE_MAX);
        QueryWrapper<VectorRebuildJobRecord> wrapper = new QueryWrapper<VectorRebuildJobRecord>()
                .orderByDesc("create_time");
        if (status != null && !status.isBlank()) {
            wrapper.eq("status", status.trim().toUpperCase());
        }
        Page<VectorRebuildJobRecord> page = jobMapper.selectPage(new Page<>(pageNo, pageSize), wrapper);
        List<Map<String, Object>> records = new ArrayList<>(page.getRecords().size());
        for (VectorRebuildJobRecord record : page.getRecords()) {
            records.add(view(record));
        }
        return new PageResult<>(records, page.getTotal(), page.getCurrent(), page.getSize());
    }

    /**
     * 对外视图（进度百分比便于看板直接展示）。
     *
     * @param record 任务记录
     * @return 视图 Map
     */
    public Map<String, Object> view(VectorRebuildJobRecord record) {
        Map<String, Object> data = new LinkedHashMap<>();
        if (record == null) {
            return data;
        }
        int total = record.getChunkTotal() == null ? 0 : record.getChunkTotal();
        int finished = record.getChunkFinished() == null ? 0 : record.getChunkFinished();
        data.put("jobId", record.getJobId());
        data.put("status", record.getStatus());
        data.put("targetDimension", record.getTargetDimension());
        data.put("knowledgeBaseIds", readKbIds(record.getKnowledgeBaseIds()));
        data.put("chunkTotal", total);
        data.put("chunkFinished", finished);
        data.put("progress", total <= 0 ? (record.finished() ? 100 : 0) : Math.min(100, finished * 100 / total));
        data.put("triggerUser", record.getTriggerUser());
        data.put("confirm", record.getConfirm());
        data.put("createTime", record.getCreateTime());
        data.put("updateTime", record.getUpdateTime());
        data.put("finishTime", record.getFinishTime());
        data.put("errorMsg", record.getErrorMsg());
        data.put("durationMs", durationMs(record));
        return data;
    }

    /**
     * 标记失败（重建本身失败时由调用方写入）。
     *
     * @param jobId 任务ID
     * @param error 失败原因
     */
    public void markFailed(String jobId, String error) {
        updateTerminal(jobId, VectorRebuildJobRecord.STATUS_FAILED, error);
    }

    /**
     * 标记已回滚。
     *
     * @param jobId 任务ID
     * @param error 回滚说明
     */
    public void markRollback(String jobId, String error) {
        updateTerminal(jobId, VectorRebuildJobRecord.STATUS_ROLLBACK, error);
    }

    /**
     * 重启续跑：把未结束的任务重新置 RUNNING 并重新提交异步向量化。
     *
     * @return 恢复的任务数
     */
    @EventListener(ApplicationReadyEvent.class)
    public void recoverOnReady() {
        try {
            int recovered = recoverUnfinished();
            if (recovered > 0) {
                log.warn("{}启动恢复：{} 个未完成的重建任务已重新提交向量化", LOG_TAG, recovered);
            }
        } catch (RuntimeException ex) {
            log.warn("{}启动恢复失败（不影响启动）| 原因={}", LOG_TAG, ex.toString());
        }
    }

    /**
     * 加载未完成任务并续跑（独立方法便于单测直接调用）。
     *
     * @return 恢复的任务数
     */
    public int recoverUnfinished() {
        QueryWrapper<VectorRebuildJobRecord> wrapper = new QueryWrapper<VectorRebuildJobRecord>()
                .in("status", List.of(VectorRebuildJobRecord.STATUS_INIT, VectorRebuildJobRecord.STATUS_RUNNING))
                .orderByAsc("create_time");
        List<VectorRebuildJobRecord> jobs = jobMapper.selectList(wrapper);
        int recovered = 0;
        for (VectorRebuildJobRecord job : jobs) {
            if (job.finished()) {
                continue;
            }
            List<Long> kbIds = readKbIds(job.getKnowledgeBaseIds());
            int triggered = triggerRevectorization(kbIds);
            markRunning(job.getJobId());
            tagSpan("recover:" + job.getJobId());
            log.warn("{}任务恢复 | jobId={} | 知识库={} | 重新提交={}", LOG_TAG, job.getJobId(), kbIds, triggered);
            recovered++;
        }
        return recovered;
    }

    /**
     * watchdog：周期回算进度，完成则 SUCCESS，超时则 FAILED。
     *
     * <p>用 {@code fixedDelay} 而不是 {@code cron}：任务多久跑一次不重要，
     * 重要的是"上一次跑完之后间隔多久再跑"，避免堆积。</p>
     */
    @Scheduled(fixedDelayString = "${app.rag.vector.rebuild-job-refresh-ms:15000}",
            initialDelayString = "${app.rag.vector.rebuild-job-refresh-ms:15000}")
    public void refreshRunning() {
        List<VectorRebuildJobRecord> jobs;
        try {
            jobs = jobMapper.selectList(new QueryWrapper<VectorRebuildJobRecord>()
                    .eq("status", VectorRebuildJobRecord.STATUS_RUNNING)
                    .orderByAsc("create_time"));
        } catch (RuntimeException ex) {
            log.warn("{}进度回算跳过（读取任务失败）| 原因={}", LOG_TAG, ex.toString());
            return;
        }
        for (VectorRebuildJobRecord job : jobs) {
            try {
                refreshOne(job);
            } catch (RuntimeException ex) {
                log.warn("{}进度回算失败 | jobId={} | 原因={}", LOG_TAG, job.getJobId(), ex.toString());
            }
        }
    }

    /**
     * 回算单个任务。
     *
     * @param job 任务记录
     */
    void refreshOne(VectorRebuildJobRecord job) {
        List<VectorRebuildJobItem> items = listItems(job.getJobId());
        if (!items.isEmpty()) {
            // 【P5-04】有子项就按库回算：全局进度只是子项之和，真正的"卡在谁"由子项回答。
            refreshWithItems(job, items);
            return;
        }
        // 兼容 P5-03 期间创建、升级时仍在 RUNNING 的老任务（没有子项，只能按全局回算）。
        refreshLegacy(job);
    }

    /**
     * 【P5-04】按知识库回算：逐子项更新进度与状态，再聚合到主任务。
     *
     * <p>聚合口径：全局 {@code chunk_total/chunk_finished} 一律重算为子项之和，
     * 而不是沿用创建时快照——重触发只跑部分库时，快照会虚高。</p>
     *
     * @param job   主任务
     * @param items 子项列表
     */
    void refreshWithItems(VectorRebuildJobRecord job, List<VectorRebuildJobItem> items) {
        LocalDateTime now = LocalDateTime.now();
        int total = 0;
        int finished = 0;
        List<String> failures = new ArrayList<>();
        boolean allSuccess = true;
        for (VectorRebuildJobItem item : items) {
            refreshItem(item, now, failures);
            total += item.getChunkTotal() == null ? 0 : item.getChunkTotal();
            finished += item.getChunkFinished() == null ? 0 : item.getChunkFinished();
            if (!VectorRebuildJobItem.STATUS_SUCCESS.equals(item.getStatus())) {
                allSuccess = false;
            }
        }
        jobMapper.update(null, new UpdateWrapper<VectorRebuildJobRecord>()
                .set("chunk_total", total)
                .set("chunk_finished", finished)
                .set("update_time", now)
                .eq("job_id", job.getJobId()));
        job.setChunkTotal(total);
        job.setChunkFinished(finished);

        if (!failures.isEmpty()) {
            markFailed(job.getJobId(), "部分知识库向量化失败：" + String.join("；", failures));
            recordDuration(job, "failed");
            tagSpan("failed:" + job.getJobId());
            return;
        }
        if (allSuccess) {
            jobMapper.update(null, new UpdateWrapper<VectorRebuildJobRecord>()
                    .set("status", VectorRebuildJobRecord.STATUS_SUCCESS)
                    .set("chunk_finished", total)
                    .set("update_time", now)
                    .set("finish_time", now)
                    .eq("job_id", job.getJobId()));
            job.setStatus(VectorRebuildJobRecord.STATUS_SUCCESS);
            job.setFinishTime(now);
            recordDuration(job, "success");
            tagSpan("success:" + job.getJobId());
            log.info("{}任务完成（全部知识库）| jobId={} | 库数={} | 切片={}/{}",
                    LOG_TAG, job.getJobId(), items.size(), total, total);
        }
    }

    /**
     * 【P5-04】回算单个知识库子项。
     *
     * <p>子项失败目前只有一种来源：超时。worker 内部异常不会回调到这里，
     * 所以"库报错"在本轮等价于"这个库在超时窗口内没跑完"。</p>
     *
     * @param item     子项
     * @param now      当前时间
     * @param failures 失败汇总收集器（供主任务拼 error_msg）
     */
    void refreshItem(VectorRebuildJobItem item, LocalDateTime now, List<String> failures) {
        if (VectorRebuildJobItem.STATUS_FAILED.equals(item.getStatus())) {
            failures.add(describeFailure(item));
            return;
        }
        if (VectorRebuildJobItem.STATUS_SUCCESS.equals(item.getStatus())) {
            return;
        }
        int total = item.getChunkTotal() == null ? 0 : item.getChunkTotal();
        int finished = countFinishedChunks(List.of(item.getKbId()));
        item.setChunkFinished(finished);
        if (finished >= total) {
            item.setStatus(VectorRebuildJobItem.STATUS_SUCCESS);
            item.setFinishTime(now);
            updateItem(item);
            recordKbDuration(item, "success");
            tagSpan("kb-success:" + item.getKbId());
            return;
        }
        if (item.getCreateTime() != null && item.getCreateTime().plus(JOB_TIMEOUT).isBefore(now)) {
            item.setStatus(VectorRebuildJobItem.STATUS_FAILED);
            item.setErrorMsg(truncate("知识库向量化超时：已运行超过 " + JOB_TIMEOUT.toMinutes()
                    + " 分钟，进度 " + finished + "/" + total + "；可调用 retrigger 只重试该库"));
            item.setFinishTime(now);
            updateItem(item);
            recordKbDuration(item, "timeout");
            failures.add(describeFailure(item));
            return;
        }
        item.setStatus(VectorRebuildJobItem.STATUS_RUNNING);
        updateItem(item);
    }

    /**
     * 【P5-04】分页查询：支持"只看有失败子项的任务"。
     *
     * @param current    页码
     * @param size       每页条数
     * @param status     主任务状态过滤（可空）
     * @param failedOnly true=只返回存在 FAILED 子项的任务
     * @return 分页结果
     */
    public PageResult<Map<String, Object>> list(long current, long size, String status, boolean failedOnly) {
        long pageNo = current < 1 ? 1L : current;
        long pageSize = size < 1 ? 10L : Math.min(size, PAGE_SIZE_MAX);
        List<String> failedJobIds = failedJobIds();
        if (failedOnly && failedJobIds.isEmpty()) {
            return new PageResult<>(new ArrayList<>(), 0L, pageNo, pageSize);
        }
        QueryWrapper<VectorRebuildJobRecord> wrapper = new QueryWrapper<VectorRebuildJobRecord>()
                .orderByDesc("create_time");
        if (status != null && !status.isBlank()) {
            wrapper.eq("status", status.trim().toUpperCase());
        }
        if (failedOnly) {
            wrapper.in("job_id", failedJobIds);
        }
        Page<VectorRebuildJobRecord> page = jobMapper.selectPage(new Page<>(pageNo, pageSize), wrapper);
        List<Map<String, Object>> records = new ArrayList<>(page.getRecords().size());
        for (VectorRebuildJobRecord record : page.getRecords()) {
            records.add(view(record));
        }
        return new PageResult<>(records, page.getTotal(), page.getCurrent(), page.getSize());
    }

    /**
     * 【P5-04】任务详情 + 子项列表（每个知识库独立进度、状态、报错）。
     *
     * @param record 主任务
     * @return 视图
     */
    public Map<String, Object> viewWithItems(VectorRebuildJobRecord record) {
        Map<String, Object> data = view(record);
        if (record == null) {
            return data;
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (VectorRebuildJobItem item : listItems(record.getJobId())) {
            items.add(viewItem(item));
        }
        data.put("items", items);
        data.put("failedCount", countItems(items, VectorRebuildJobItem.STATUS_FAILED));
        data.put("successCount", countItems(items, VectorRebuildJobItem.STATUS_SUCCESS));
        return data;
    }

    /**
     * 【P5-04】只重试失败子项。
     *
     * @param jobId   任务ID
     * @param confirm 必须为 true
     * @param operator 操作人（写日志与审计）
     * @return 重触发结果：retriedKbIds / skippedKbIds / triggeredJobs
     */
    public Map<String, Object> retrigger(String jobId, boolean confirm, String operator) {
        if (modelProperties != null && !modelProperties.collectionRebuildEnabled()) {
            throw new BizException(ErrorCode.PARAM_ERROR,
                    "重触发能力未开启：请先设置 app.rag.model.collection-rebuild.enabled=true");
        }
        if (!confirm) {
            throw new BizException(ErrorCode.PARAM_ERROR, "重触发会重新提交向量化，必须显式确认 confirm=true");
        }
        VectorRebuildJobRecord job = get(jobId);
        if (job == null) {
            throw new BizException(ErrorCode.RESOURCE_NOT_FOUND, "重建任务不存在或已被清理：jobId=" + jobId);
        }
        if (VectorRebuildJobRecord.STATUS_SUCCESS.equals(job.getStatus())) {
            throw new BizException(ErrorCode.PARAM_ERROR,
                    "主任务已成功完成，无需重触发；如需重新向量化请重新发起重建（会重建集合）");
        }
        List<VectorRebuildJobItem> items = listItems(jobId);
        List<Long> retried = new ArrayList<>();
        List<Long> skipped = new ArrayList<>();
        List<Long> exceeded = new ArrayList<>();
        int maxRetry = modelProperties == null ? 3 : modelProperties.safeMaxItemRetry();
        LocalDateTime now = LocalDateTime.now();
        for (VectorRebuildJobItem item : items) {
            if (VectorRebuildJobItem.STATUS_SUCCESS.equals(item.getStatus())) {
                skipped.add(item.getKbId());
                continue;
            }
            if (!VectorRebuildJobItem.STATUS_FAILED.equals(item.getStatus())) {
                // 仍在跑的子项不重复提交，避免同一库被两个批次同时向量化。
                skipped.add(item.getKbId());
                continue;
            }
            int used = item.getRetryTimes() == null ? 0 : item.getRetryTimes();
            if (used >= maxRetry) {
                // 【P5-05】达到上限：不再提交向量化，也不改状态——保留 FAILED 让运维看见"要人工处理"。
                exceeded.add(item.getKbId());
                recordItemRetry(item.getKbId(), true);
                log.warn("{}子项重试已达上限，拒绝重试 | jobId={} | kbId={} | 已重试={} | 上限={}",
                        LOG_TAG, jobId, item.getKbId(), used, maxRetry);
                continue;
            }
            itemMapper.update(null, new UpdateWrapper<VectorRebuildJobItem>()
                    .set("status", VectorRebuildJobItem.STATUS_RUNNING)
                    .set("chunk_finished", 0)
                    .set("error_msg", null)
                    .set("finish_time", null)
                    // 重触发即"重新开始计时"：否则上一个超时窗口会立刻把它再判失败一次。
                    .set("create_time", now)
                    // 【P5-05】次数 +1 与状态重置在同一条 UPDATE 里完成：分开写会出现
                    // "状态已 RUNNING 但次数没加"的中间态，进程被杀就永远少记一次。
                    .set("retry_times", used + 1)
                    .eq("id", item.getId()));
            retried.add(item.getKbId());
            recordItemRetry(item.getKbId(), false);
            log.info("{}子项重试提交 | jobId={} | kbId={} | 第 {} 次（上限 {}）",
                    LOG_TAG, jobId, item.getKbId(), used + 1, maxRetry);
        }
        if (retried.isEmpty()) {
            if (!exceeded.isEmpty()) {
                throw new BizException(ErrorCode.PARAM_ERROR,
                        "该知识库已达到最大重试次数，请人工排查问题后新建重建任务；已达上限的库=" + exceeded);
            }
            throw new BizException(ErrorCode.PARAM_ERROR,
                    "没有失败的知识库需要重试；当前状态=" + job.getStatus() + "，成功库=" + skipped);
        }
        jobMapper.update(null, new UpdateWrapper<VectorRebuildJobRecord>()
                .set("status", VectorRebuildJobRecord.STATUS_RUNNING)
                .set("error_msg", null)
                .set("finish_time", null)
                .set("update_time", now)
                .eq("job_id", jobId));
        int triggered = triggerRevectorization(retried);
        recordRetrigger("success");
        log.info("{}失败子项重触发 | jobId={} | 操作人={} | 重试库={} | 跳过库={} | 提交={}",
                LOG_TAG, jobId, operator, retried, skipped, triggered);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("jobId", jobId);
        data.put("status", VectorRebuildJobRecord.STATUS_RUNNING);
        data.put("retriedKbIds", retried);
        data.put("skippedKbIds", skipped);
        data.put("exceededKbIds", exceeded);
        data.put("maxItemRetry", maxRetry);
        data.put("triggeredJobs", triggered);
        data.put("operator", operator == null || operator.isBlank() ? "unknown" : operator);
        data.put("note", "只重试失败的知识库；集合不会重建，向量化期间向量路可能只有部分库可查");
        return data;
    }
    /**
     * 由重建服务调用：把任务置 RUNNING 并记录初始进度。
     *
     * @param jobId 任务ID
     */
    public void markRunning(String jobId) {
        try {
            jobMapper.update(null, new UpdateWrapper<VectorRebuildJobRecord>()
                    .set("status", VectorRebuildJobRecord.STATUS_RUNNING)
                    .set("update_time", LocalDateTime.now())
                    .eq("job_id", jobId));
            markItemsRunning(jobId);
        } catch (RuntimeException ex) {
            log.warn("{}标记 RUNNING 失败 | jobId={} | 原因={}", LOG_TAG, jobId, ex.toString());
        }
    }

    /**
     * 统计这批库里已完成的切片数（进度口径）。
     *
     * @param kbIds 知识库
     * @return 已完成切片数
     */
    int countFinishedChunks(List<Long> kbIds) {
        if (kbIds == null || kbIds.isEmpty()) {
            return 0;
        }
        try {
            Long count = chunkMapper.selectCount(new QueryWrapper<KbChunk>()
                    .in("kb_id", kbIds)
                    .eq("vector_status", KbChunk.VECTOR_STATUS_DONE));
            return count == null ? 0 : count.intValue();
        } catch (RuntimeException ex) {
            log.warn("{}统计已完成切片失败 | 原因={}", LOG_TAG, ex.toString());
            return 0;
        }
    }

    /**
     * 统计这批库的切片总数（创建任务时的基线）。
     *
     * @param kbIds 知识库
     * @return 切片总数
     */
    public int countTotalChunks(List<Long> kbIds) {
        if (kbIds == null || kbIds.isEmpty()) {
            return 0;
        }
        try {
            Long count = chunkMapper.selectCount(new QueryWrapper<KbChunk>().in("kb_id", kbIds));
            return count == null ? 0 : count.intValue();
        } catch (RuntimeException ex) {
            log.warn("{}统计切片总数失败 | 原因={}", LOG_TAG, ex.toString());
            return 0;
        }
    }

    /**
     * P5-03 老口径回算（无子项时使用）：只看全局已完成切片数。
     *
     * @param job 主任务
     */
    void refreshLegacy(VectorRebuildJobRecord job) {
        List<Long> kbIds = readKbIds(job.getKnowledgeBaseIds());
        int finished = countFinishedChunks(kbIds);
        int total = job.getChunkTotal() == null ? 0 : job.getChunkTotal();
        boolean allDone = finished >= total && total > 0;
        boolean emptyJob = total == 0;
        LocalDateTime now = LocalDateTime.now();
        if (allDone || emptyJob) {
            jobMapper.update(null, new UpdateWrapper<VectorRebuildJobRecord>()
                    .set("status", VectorRebuildJobRecord.STATUS_SUCCESS)
                    .set("chunk_finished", total)
                    .set("update_time", now)
                    .set("finish_time", now)
                    .eq("job_id", job.getJobId()));
            job.setStatus(VectorRebuildJobRecord.STATUS_SUCCESS);
            job.setChunkFinished(total);
            job.setFinishTime(now);
            recordDuration(job, "success");
            tagSpan("success:" + job.getJobId());
            log.info("{}任务完成 | jobId={} | 切片={}/{}", LOG_TAG, job.getJobId(), total, total);
            return;
        }
        jobMapper.update(null, new UpdateWrapper<VectorRebuildJobRecord>()
                .set("chunk_finished", finished)
                .set("update_time", now)
                .eq("job_id", job.getJobId()));
        if (job.getCreateTime() != null && job.getCreateTime().plus(JOB_TIMEOUT).isBefore(now)) {
            markFailed(job.getJobId(),
                    "任务超时未完成：已运行超过 " + JOB_TIMEOUT.toMinutes() + " 分钟，进度 "
                            + finished + "/" + total + "；请确认向量化服务状态后人工重新发起");
            recordDuration(job, "timeout");
            tagSpan("timeout:" + job.getJobId());
        }
    }

    /**
     * 【P5-04】创建子项：一个知识库一条。
     *
     * <p>切片总数按库单独统计（不是把全局数平均分配），否则多库之间的进度会互相"借"。</p>
     *
     * @param jobId 任务ID
     * @param kbIds 知识库列表
     * @param now   创建时间
     */
    void createItems(String jobId, List<Long> kbIds, LocalDateTime now) {
        if (itemMapper == null || jobId == null || jobId.isBlank() || kbIds == null || kbIds.isEmpty()) {
            return;
        }
        for (Long kbId : kbIds) {
            if (kbId == null) {
                continue;
            }
            VectorRebuildJobItem item = new VectorRebuildJobItem();
            item.setJobId(jobId);
            item.setKbId(kbId);
            item.setKbName(kbName(kbId));
            item.setStatus(VectorRebuildJobItem.STATUS_INIT);
            item.setChunkTotal(countTotalChunks(List.of(kbId)));
            item.setChunkFinished(0);
            item.setCreateTime(now);
            try {
                itemMapper.insert(item);
            } catch (RuntimeException ex) {
                log.warn("{}子项落库失败（任务继续，仅影响该库进度展示）| jobId={} | kbId={} | 原因={}",
                        LOG_TAG, jobId, kbId, ex.toString());
            }
        }
    }

    /**
     * 查询子项（按知识库ID升序，便于对照列表稳定）。
     *
     * @param jobId 任务ID
     * @return 子项列表（Mapper 未装配时返回空列表）
     */
    public List<VectorRebuildJobItem> listItems(String jobId) {
        if (itemMapper == null || jobId == null || jobId.isBlank()) {
            return List.of();
        }
        try {
            return itemMapper.selectList(new QueryWrapper<VectorRebuildJobItem>()
                    .eq("job_id", jobId)
                    .orderByAsc("kb_id"));
        } catch (RuntimeException ex) {
            log.warn("{}读取子项失败 | jobId={} | 原因={}", LOG_TAG, jobId, ex.toString());
            return List.of();
        }
    }

    /** INIT → RUNNING（任务真正开始调度时调用；重触发走自己的更新语句）。 */
    void markItemsRunning(String jobId) {
        if (itemMapper == null) {
            return;
        }
        try {
            itemMapper.update(null, new UpdateWrapper<VectorRebuildJobItem>()
                    .set("status", VectorRebuildJobItem.STATUS_RUNNING)
                    .eq("job_id", jobId)
                    .eq("status", VectorRebuildJobItem.STATUS_INIT));
        } catch (RuntimeException ex) {
            log.warn("{}子项置 RUNNING 失败 | jobId={} | 原因={}", LOG_TAG, jobId, ex.toString());
        }
    }

    /** 子项进度写库（updateById 忽略 null 字段，所以 finishTime 为空时不会被清掉）。 */
    private void updateItem(VectorRebuildJobItem item) {
        if (itemMapper == null || item.getId() == null) {
            return;
        }
        try {
            itemMapper.updateById(item);
        } catch (RuntimeException ex) {
            log.warn("{}子项进度写库失败 | jobId={} | kbId={} | 原因={}",
                    LOG_TAG, item.getJobId(), item.getKbId(), ex.toString());
        }
    }

    /** 失败子项的一句话描述（拼进主任务 error_msg）。 */
    private String describeFailure(VectorRebuildJobItem item) {
        String name = item.getKbName() == null || item.getKbName().isBlank()
                ? "kbId=" + item.getKbId() : item.getKbName() + "(kbId=" + item.getKbId() + ")";
        return name + "：" + (item.getErrorMsg() == null ? "未知原因" : item.getErrorMsg());
    }

    /** 存在 FAILED 子项的任务ID（去重，用 LinkedHashSet 保序）。 */
    private List<String> failedJobIds() {
        if (itemMapper == null) {
            return List.of();
        }
        try {
            List<VectorRebuildJobItem> failed = itemMapper.selectList(new QueryWrapper<VectorRebuildJobItem>()
                    .eq("status", VectorRebuildJobItem.STATUS_FAILED));
            java.util.Set<String> ids = new java.util.LinkedHashSet<>();
            for (VectorRebuildJobItem item : failed) {
                if (item.getJobId() != null) {
                    ids.add(item.getJobId());
                }
            }
            return new ArrayList<>(ids);
        } catch (RuntimeException ex) {
            log.warn("{}统计失败子项失败 | 原因={}", LOG_TAG, ex.toString());
            return List.of();
        }
    }

    /** 统计子项视图里某状态的数量。 */
    private int countItems(List<Map<String, Object>> items, String status) {
        int count = 0;
        for (Map<String, Object> item : items) {
            if (status.equals(item.get("status"))) {
                count++;
            }
        }
        return count;
    }

    /** 子项视图（进度百分比与主任务同口径）。 */
    public Map<String, Object> viewItem(VectorRebuildJobItem item) {
        Map<String, Object> data = new LinkedHashMap<>();
        int total = item.getChunkTotal() == null ? 0 : item.getChunkTotal();
        int finished = item.getChunkFinished() == null ? 0 : item.getChunkFinished();
        data.put("kbId", item.getKbId());
        data.put("kbName", item.getKbName());
        data.put("status", item.getStatus());
        data.put("chunkTotal", total);
        data.put("chunkFinished", finished);
        data.put("progress", total <= 0 ? (VectorRebuildJobItem.STATUS_SUCCESS.equals(item.getStatus()) ? 100 : 0)
                : Math.min(100, finished * 100 / total));
        data.put("errorMsg", item.getErrorMsg());
        data.put("createTime", item.getCreateTime());
        data.put("finishTime", item.getFinishTime());
        LocalDateTime end = item.getFinishTime() == null ? LocalDateTime.now() : item.getFinishTime();
        data.put("durationMs", item.getCreateTime() == null ? 0L
                : Math.max(0L, Duration.between(item.getCreateTime(), end).toMillis()));
        return data;
    }

    /** 知识库名称快照（取不到就留空，不让一次改名拖垮重建任务）。 */
    private String kbName(Long kbId) {
        if (knowledgeBaseMapper == null) {
            return null;
        }
        try {
            KnowledgeBase kb = knowledgeBaseMapper.selectById(kbId);
            return kb == null ? null : kb.getName();
        } catch (RuntimeException ex) {
            log.warn("{}读取知识库名称失败 | kbId={} | 原因={}", LOG_TAG, kbId, ex.toString());
            return null;
        }
    }

    /** 【P5-04】单库耗时直方图（标签 kb_id，便于定位慢库）。 */
    private void recordKbDuration(VectorRebuildJobItem item, String outcome) {
        if (metrics == null || item.getKbId() == null) {
            return;
        }
        try {
            LocalDateTime end = item.getFinishTime() == null ? LocalDateTime.now() : item.getFinishTime();
            long cost = item.getCreateTime() == null ? 0L
                    : Math.max(0L, Duration.between(item.getCreateTime(), end).toMillis());
            metrics.recordVectorRebuildKbDuration(outcome, String.valueOf(item.getKbId()), cost);
        } catch (RuntimeException ex) {
            log.warn("{}单库耗时打点失败 | 原因={}", LOG_TAG, ex.toString());
        }
    }

    /** 【P5-04】重触发计数（成功/拒绝都记，便于看板发现"总在重试同一批库"）。 */
    private void recordRetrigger(String outcome) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordVectorRebuildRetrigger(outcome);
        } catch (RuntimeException ex) {
            log.warn("{}重触发打点失败 | 原因={}", LOG_TAG, ex.toString());
        }
    }

    /**
     * 【P5-05】子项重试打点（正常提交 / 超限拒绝）。
     *
     * @param kbId        知识库 ID
     * @param exceedLimit 是否因超限被拒绝
     */
    private void recordItemRetry(Long kbId, boolean exceedLimit) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordVectorRebuildItemRetry(kbId, exceedLimit);
        } catch (RuntimeException ex) {
            log.warn("{}子项重试打点失败 | kbId={} | 原因={}", LOG_TAG, kbId, ex.toString());
        }
    }

    /** 终止态写入（失败/回滚共用）。 */
    private void updateTerminal(String jobId, String status, String error) {
        if (jobId == null || jobId.isBlank()) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        try {
            jobMapper.update(null, new UpdateWrapper<VectorRebuildJobRecord>()
                    .set("status", status)
                    .set("error_msg", truncate(error))
                    .set("update_time", now)
                    .set("finish_time", now)
                    .eq("job_id", jobId));
            log.warn("{}任务结束 | jobId={} | 状态={} | 原因={}", LOG_TAG, jobId, status, error);
        } catch (RuntimeException ex) {
            log.error("{}终止态写入失败 | jobId={} | 状态={} | 原因={}", LOG_TAG, jobId, status, ex.toString());
        }
    }

    /** 逐库提交异步向量化（幂等：worker 只取未完成切片）。 */
    private int triggerRevectorization(List<Long> kbIds) {
        int triggered = 0;
        for (Long kbId : kbIds) {
            try {
                vectorizationWorker.vectorizeKnowledgeBaseAsync(kbId, REBUILD_BATCH_LIMIT);
                triggered++;
            } catch (RuntimeException ex) {
                log.warn("{}重新提交向量化失败 | kbId={} | 原因={}", LOG_TAG, kbId, ex.toString());
            }
        }
        return triggered;
    }

    /** 任务时长（毫秒）：结束时间优先，否则用当前时间估算。 */
    private long durationMs(VectorRebuildJobRecord record) {
        LocalDateTime start = record.getCreateTime();
        if (start == null) {
            return 0L;
        }
        LocalDateTime end = record.getFinishTime() == null ? LocalDateTime.now() : record.getFinishTime();
        return Math.max(0L, Duration.between(start, end).toMillis());
    }

    /** 记录全生命周期耗时直方图（埋点异常只告警）。 */
    private void recordDuration(VectorRebuildJobRecord job, String outcome) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordVectorRebuildJobDuration(outcome, durationMs(job));
        } catch (RuntimeException ex) {
            log.warn("{}任务耗时打点失败 | 原因={}", LOG_TAG, ex.toString());
        }
    }

    /** 给当前 span 打 job_id 标记（不碰 span-tag 白名单）。 */
    private void tagSpan(String stage) {
        if (tracer == null) {
            return;
        }
        try {
            io.micrometer.tracing.Span span = tracer.currentSpan();
            if (span != null) {
                span.tag("vector-rebuild-job", stage);
            }
        } catch (RuntimeException ignored) {
            // 打标失败不影响任务
        }
    }

    /** 知识库列表 → JSON。 */
    private String writeKbIds(List<Long> kbIds) {
        try {
            return objectMapper.writeValueAsString(kbIds == null ? List.of() : kbIds);
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException ex) {
            log.warn("{}知识库列表序列化失败，按空数组存储 | 原因={}", LOG_TAG, ex.toString());
            return "[]";
        }
    }

    /** JSON → 知识库列表（脏数据按空数组处理，不让账本拖垮续跑）。 */
    private List<Long> readKbIds(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<Long> ids = objectMapper.readValue(json, new TypeReference<List<Long>>() {
            });
            return ids == null ? List.of() : ids;
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException ex) {
            log.warn("{}知识库列表解析失败，按空数组处理 | 原因={}", LOG_TAG, ex.toString());
            return List.of();
        }
    }

    /** 截断错误信息到 500（与表定义一致）。 */
    private String truncate(String error) {
        if (error == null) {
            return null;
        }
        return error.length() <= 500 ? error : error.substring(0, 500);
    }
}
