package com.enterprise.kb.rag.redis;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 【P3-24】批量 pipeline 配置校验器。
 *
 * <p>校验策略与 P3-22/P3-23 一致：**总开关关闭时整块跳过**（允许先关开关再清理非法子项），
 * 违规只拒绝本次刷新、保留上一版快照，不阻断业务。</p>
 *
 * <p>跨字段规则：{@code maxBatchSize} 必须 ≥ {@code batchThreshold}，否则「阈值触发」永远先被
 * 上限截断，等于阈值配置失效；这条规则无法用单字段注解表达，因此在此补校验。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagRedisBatchValidator {

    /** 阈值上限（与 {@link RagRedisBatchProperties} 的 {@code @Max(500)} 保持一致） */
    private static final int MAX_BATCH_THRESHOLD = 500;

    /** 批量上限的最大值 */
    private static final int MAX_BATCH_SIZE_LIMIT = 1000;

    /** 合并窗口上限（纳秒，5 秒） */
    private static final long MAX_BATCH_WAIT_NANOS = 5_000_000_000L;

    /** 排除前缀条数上限 */
    private static final int MAX_EXCLUDE_KEYS = RagRedisBatchProperties.MAX_EXCLUDE_KEYS;

    /** 排除前缀单项长度上限 */
    private static final int MAX_EXCLUDE_KEY_LENGTH = 200;

    /** JSR380 校验器 */
    private final Validator validator;

    /**
     * 校验候选配置。
     *
     * @param candidate 候选属性
     * @return 校验结果
     */
    public Result validate(RagRedisBatchProperties candidate) {
        List<String> violations = new ArrayList<>();
        if (candidate == null) {
            violations.add("配置对象不能为空");
            return Result.rejected(violations);
        }
        if (!candidate.isEnableBatchPipeline()) {
            return Result.ok();
        }
        Set<ConstraintViolation<RagRedisBatchProperties>> findings = validator.validate(candidate);
        for (ConstraintViolation<RagRedisBatchProperties> finding : findings) {
            violations.add(finding.getPropertyPath() + " " + finding.getMessage()
                    + "（实际=" + finding.getInvalidValue() + "）");
        }
        int threshold = candidate.getBatchThreshold();
        int maxBatchSize = candidate.getMaxBatchSize();
        if (threshold > MAX_BATCH_THRESHOLD) {
            violations.add("batchThreshold 不能超过 " + MAX_BATCH_THRESHOLD + "（实际=" + threshold + "）");
        }
        if (maxBatchSize > MAX_BATCH_SIZE_LIMIT) {
            violations.add("maxBatchSize 不能超过 " + MAX_BATCH_SIZE_LIMIT + "（实际=" + maxBatchSize + "）");
        }
        if (maxBatchSize > 0 && threshold > 0 && maxBatchSize < threshold) {
            violations.add("maxBatchSize 必须大于等于 batchThreshold（实际 maxBatchSize=" + maxBatchSize
                    + "，batchThreshold=" + threshold + "）");
        }
        if (candidate.getBatchWaitNanos() > MAX_BATCH_WAIT_NANOS) {
            violations.add("batchWaitNanos 不能超过 " + MAX_BATCH_WAIT_NANOS
                    + "（实际=" + candidate.getBatchWaitNanos() + "）");
        }
        List<String> prefixes = candidate.excludePrefixes();
        if (prefixes.size() > MAX_EXCLUDE_KEYS) {
            violations.add("pipelineExcludeKeys 条数不能超过 " + MAX_EXCLUDE_KEYS + "（实际=" + prefixes.size() + "）");
        }
        for (String prefix : prefixes) {
            if (prefix.length() > MAX_EXCLUDE_KEY_LENGTH) {
                violations.add("pipelineExcludeKeys 单项长度不能超过 " + MAX_EXCLUDE_KEY_LENGTH
                        + "（实际=" + prefix.length() + "）");
            }
        }
        return violations.isEmpty() ? Result.ok() : Result.rejected(violations);
    }

    /**
     * 校验结果。
     *
     * @param valid      是否合法
     * @param violations 违规明细
     */
    public record Result(boolean valid, List<String> violations) {

        /**
         * 合法。
         *
         * @return 结果
         */
        public static Result ok() {
            return new Result(true, List.of());
        }

        /**
         * 非法。
         *
         * @param violations 违规明细
         * @return 结果
         */
        public static Result rejected(List<String> violations) {
            return new Result(false, List.copyOf(violations));
        }

        /**
         * 违规单行化（日志用）。
         *
         * @return 单行文本
         */
        public String describe() {
            return violations.isEmpty() ? "-" : String.join("；", violations);
        }
    }
}
