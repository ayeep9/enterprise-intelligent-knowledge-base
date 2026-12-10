package com.enterprise.kb.vector.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.vector.config.VectorGcProperties;
import com.enterprise.kb.vector.dto.ManualRetryResult;
import com.enterprise.kb.vector.dto.VectorDeadLetterQuery;
import com.enterprise.kb.vector.dto.VectorDeadLetterResponse;
import com.enterprise.kb.vector.entity.VectorDeleteDeadLetter;
import com.enterprise.kb.vector.mapper.VectorDeleteDeadLetterMapper;
import com.enterprise.kb.vector.metrics.VectorMetricsConstant;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 【P2-03】归档死信人工处理服务（后台运维入口）。
 *
 * <p><b>职责边界（最小侵入）</b>：只做"读死信 + 触发一次向量删除 + 回写死信状态"，
 * <b>不重复实现向量删除逻辑</b>——执行动作直接复用
 * {@link VectorDeleteService#deleteWithRetry}（带短时重试、且<b>不</b>写新死信，避免"重试失败又生一条死信"的递归）。
 * 原有死信补偿（{@link VectorDeleteRetryService}）与 GC（{@link VectorGarbageCollectService}）代码零改动。</p>
 *
 * <p><b>幂等与状态约束</b>：仅 {@code status = 2}（已归档）的死信允许人工重试。
 * 该状态意味着自动补偿已放弃（超过 max_retry），人工介入是唯一出口；
 * 对 0/1 状态发起重试会被直接拒绝且<b>不会</b>触发任何向量删除
 * （0=自动补偿还在管，1=已经成功，都不需要人工重复动作）。</p>
 *
 * <p><b>为什么批量限 20 条</b>：人工重试会真实调用 Milvus 删除，批量过大等于对向量库发起突发压力，
 * 因此单次上限 20 条（配合接口限流，见 {@code kb.ratelimit.path-patterns}）。</p>
 *
 * <p><b>失败语义</b>：重试失败时<b>保留 status = 2</b>（仍是归档状态，可再次人工重试），
 * 只累加 retry_count 并更新 error_msg，便于运维判断"到底试了几次、最近一次为什么失败"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VectorDeadLetterAdminService {

    /** 【P2-03】批量重试单次上限：避免一次性对 Milvus 发起过大突发请求 */
    public static final int BATCH_RETRY_MAX = 20;

    /** 【P2-03】分页单页上限：防止前端传超大 size 拖垮数据库 */
    private static final long PAGE_SIZE_MAX = 100L;

    private final VectorDeleteDeadLetterMapper deadLetterMapper;

    private final VectorDeleteService vectorDeleteService;

    private final VectorGcProperties properties;

    /** 【P2-03 埋点】指标注册表：仅用于观测 */
    private final MeterRegistry meterRegistry;

    /**
     * 【P6-04 任务 5.2】按知识库限流器（可选：单测未装配时退化为不限流）。
     *
     * <p>字段注入而非构造器参数：这个类的构造器被存量单测固定为 4 参，
     * 加参数会让所有手工 {@code new} 的用例失效（E 系列多构造器事故的同类教训）。</p>
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private VectorDeadLetterKbRateLimiter kbRateLimiter;

    /**
     * 分页查询死信（支持状态/知识库/文档/创建时间区间筛选）。
     *
     * @param query 查询条件（可空）
     * @return 分页结果
     */
    public PageResult<VectorDeadLetterResponse> page(VectorDeadLetterQuery query) {
        VectorDeadLetterQuery condition = query == null ? new VectorDeadLetterQuery() : query;
        long current = condition.getCurrent() == null || condition.getCurrent() < 1 ? 1L : condition.getCurrent();
        long size = condition.getSize() == null || condition.getSize() < 1
                ? 10L : Math.min(condition.getSize(), PAGE_SIZE_MAX);

        Page<VectorDeleteDeadLetter> page = deadLetterMapper.selectPage(new Page<>(current, size),
                Wrappers.<VectorDeleteDeadLetter>lambdaQuery()
                        .eq(condition.getStatus() != null, VectorDeleteDeadLetter::getStatus, condition.getStatus())
                        .eq(condition.getKbId() != null, VectorDeleteDeadLetter::getKbId, condition.getKbId())
                        .eq(condition.getDocId() != null, VectorDeleteDeadLetter::getDocId, condition.getDocId())
                        .ge(condition.getStartTime() != null, VectorDeleteDeadLetter::getCreateTime, condition.getStartTime())
                        .le(condition.getEndTime() != null, VectorDeleteDeadLetter::getCreateTime, condition.getEndTime())
                        .orderByDesc(VectorDeleteDeadLetter::getId));

        List<VectorDeadLetterResponse> records = page.getRecords().stream()
                .map(VectorDeadLetterResponse::of)
                .toList();
        return new PageResult<>(records, page.getTotal(), page.getCurrent(), page.getSize());
    }

    /**
     * 查询单条死信详情。
     *
     * @param id 死信ID
     * @return 详情
     */
    public VectorDeadLetterResponse detail(Long id) {
        return VectorDeadLetterResponse.of(requireRecord(id));
    }

    /**
     * 单条人工重试（仅归档状态可重试）。
     *
     * @param id 死信ID
     * @return 执行结果
     */
    public ManualRetryResult retryOne(Long id) {
        VectorDeleteDeadLetter record = requireRecord(id);
        if (!Objects.equals(record.getStatus(), VectorDeleteDeadLetter.STATUS_ARCHIVED)) {
            // 幂等校验：非归档状态直接拒绝，且不触发任何向量删除
            throw new BusinessException(ResultCode.PARAM_ERROR,
                    "仅归档状态(2)的死信可手动重试，当前状态=" + record.getStatus()
                            + "(" + statusText(record.getStatus()) + ")");
        }
        return executeRetry(record);
    }

    /**
     * 批量人工重试：自动过滤非归档状态，逐条返回执行结果。
     *
     * @param ids 死信ID列表
     * @return 每条记录的执行结果（含被过滤记录）
     */
    public List<ManualRetryResult> retryBatch(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "请至少选择一条死信");
        }
        List<Long> distinctIds = ids.stream().filter(Objects::nonNull).distinct().toList();
        if (distinctIds.isEmpty()) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "请至少选择一条死信");
        }
        if (distinctIds.size() > BATCH_RETRY_MAX) {
            throw new BusinessException(ResultCode.PARAM_ERROR,
                    "单次最多重试 " + BATCH_RETRY_MAX + " 条，当前提交 " + distinctIds.size() + " 条");
        }

        List<ManualRetryResult> results = new ArrayList<>(distinctIds.size());
        for (Long id : distinctIds) {
            VectorDeleteDeadLetter record = deadLetterMapper.selectById(id);
            if (record == null) {
                results.add(ManualRetryResult.rejected(id, null, "死信不存在"));
                continue;
            }
            if (!Objects.equals(record.getStatus(), VectorDeleteDeadLetter.STATUS_ARCHIVED)) {
                // 自动过滤非法状态：不执行删除，但如实返回原因
                results.add(ManualRetryResult.rejected(id, record.getDocId(),
                        "非归档状态(" + record.getStatus() + ")，已跳过"));
                continue;
            }
            results.add(executeRetry(record));
        }
        log.info("【P2-03】批量人工重试完成 | 提交={} | 实际执行={} | 成功={}",
                distinctIds.size(),
                results.stream().filter(ManualRetryResult::isExecuted).count(),
                results.stream().filter(ManualRetryResult::isSuccess).count());
        return results;
    }

    /**
     * 执行一次人工重试（复用统一删除入口，不写新死信）。
     *
     * <p>【P2-10】由 private 改为 public：批量任务（{@code VectorDeadLetterBatchService}）
     * 直接复用本方法，保证"单条重试"与"批量重试"的底层行为、状态回写、埋点完全一致。</p>
     *
     * @param record 死信记录（调用方已校验为归档状态）
     * @return 执行结果
     */
    public ManualRetryResult executeRetry(VectorDeleteDeadLetter record) {
        // 【P6-04 任务 5.2】按知识库限流：单库补偿过密时直接拒绝，不触达 Milvus
        if (kbRateLimiter != null && !kbRateLimiter.tryAcquire(record.getKbId())) {
            manualRetryCounter(VectorMetricsConstant.MANUAL_RETRY_RESULT_RATE_LIMITED).increment();
            log.warn("【P6-04】人工补偿被按库限流拒绝 | 死信ID={} | kbId={} | documentId={}",
                    record.getId(), record.getKbId(), record.getDocId());
            return ManualRetryResult.rateLimited(record.getId(), record.getDocId(),
                    "该知识库补偿请求过于频繁（kbId=" + record.getKbId() + "），请稍后再试");
        }
        String error = vectorDeleteService.deleteWithRetry(record.getDocId(),
                properties.getDeleteAttempts(), properties.getDeleteRetryDelayMs());

        if (error == null) {
            deadLetterMapper.update(null, Wrappers.<VectorDeleteDeadLetter>lambdaUpdate()
                    .eq(VectorDeleteDeadLetter::getId, record.getId())
                    .set(VectorDeleteDeadLetter::getStatus, VectorDeleteDeadLetter.STATUS_SUCCESS)
                    .set(VectorDeleteDeadLetter::getErrorMsg, null)
                    .set(VectorDeleteDeadLetter::getNextRetryTime, null));
            // 【P2-03 埋点】人工重试成功
            manualRetryCounter(VectorMetricsConstant.MANUAL_RETRY_RESULT_SUCCESS).increment();
            log.info("【P2-03】人工重试成功 | 死信ID={} | documentId={} | 向量已清理",
                    record.getId(), record.getDocId());
            return ManualRetryResult.success(record.getId(), record.getDocId());
        }

        int retried = (record.getRetryCount() == null ? 0 : record.getRetryCount()) + 1;
        deadLetterMapper.update(null, Wrappers.<VectorDeleteDeadLetter>lambdaUpdate()
                .eq(VectorDeleteDeadLetter::getId, record.getId())
                .set(VectorDeleteDeadLetter::getRetryCount, retried)
                // 保留归档状态：人工仍可再次重试，避免"失败后从列表里消失"
                .set(VectorDeleteDeadLetter::getStatus, VectorDeleteDeadLetter.STATUS_ARCHIVED)
                .set(VectorDeleteDeadLetter::getErrorMsg, "人工重试失败：" + error));
        // 【P2-03 埋点】人工重试失败
        manualRetryCounter(VectorMetricsConstant.MANUAL_RETRY_RESULT_FAIL).increment();
        log.warn("【P2-03】人工重试失败 | 死信ID={} | documentId={} | 累计重试={} | 原因={}",
                record.getId(), record.getDocId(), retried, error);
        return ManualRetryResult.failed(record.getId(), record.getDocId(), "重试失败：" + error);
    }

    /**
     * 【P2-03 埋点】人工重试结果计数器。
     *
     * @param result 结果标签值（success / fail）
     * @return 计数器
     */
    private Counter manualRetryCounter(String result) {
        return Counter.builder(VectorMetricsConstant.VECTOR_DL_MANUAL_RETRY_TOTAL)
                .description("归档死信人工重试结果计数")
                .tag(VectorMetricsConstant.TAG_RESULT, result)
                .register(meterRegistry);
    }

    /**
     * 按ID取死信，不存在时抛 10003。
     *
     * @param id 死信ID
     * @return 死信记录
     */
    private VectorDeleteDeadLetter requireRecord(Long id) {
        VectorDeleteDeadLetter record = id == null ? null : deadLetterMapper.selectById(id);
        if (record == null) {
            throw new BusinessException(ResultCode.RESOURCE_NOT_FOUND, "死信记录不存在：id=" + id);
        }
        return record;
    }

    /**
     * 状态文本（用于错误提示）。
     *
     * @param status 状态值
     * @return 文本
     */
    private String statusText(Integer status) {
        if (status == null) {
            return "未知";
        }
        return switch (status) {
            case VectorDeleteDeadLetter.STATUS_PENDING -> "待重试";
            case VectorDeleteDeadLetter.STATUS_SUCCESS -> "已成功";
            case VectorDeleteDeadLetter.STATUS_ARCHIVED -> "已归档";
            default -> "未知";
        };
    }
}
