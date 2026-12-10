package com.enterprise.kb.rag.redis;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 【P3-28】L2 缓存写批量配置校验器。
 *
 * <p>沿用 P3-23~P3-27 的约定：注册/刷新前先跑一遍 JSR-380 与跨字段校验，
 * 非法配置整块拒绝、保留上一版快照，只打 WARN 不阻断启动。</p>
 *
 * @author 企业智能知识库项目组
 */
@Component
@RequiredArgsConstructor
public class RagL2WriteBatchValidator {

    /** 单批上限允许的最大值 */
    public static final int MAX_BATCH_MAX_SIZE = RagL2WriteBatchProperties.MAX_BATCH_MAX_SIZE;

    /** 提前刷出时长允许的最大值（毫秒） */
    public static final long MAX_BATCH_FLUSH_THRESHOLD_MS =
            RagL2WriteBatchProperties.MAX_BATCH_FLUSH_THRESHOLD_MS;

    private final Validator validator;

    /**
     * 校验配置。
     *
     * @param properties 配置对象
     * @return 校验结果
     */
    public Result validate(RagL2WriteBatchProperties properties) {
        return validate(properties, List.of());
    }

    /**
     * 校验配置（可追加外部违规项）。
     *
     * @param properties 配置对象
     * @param extra      外部违规项
     * @return 校验结果
     */
    public Result validate(RagL2WriteBatchProperties properties, List<String> extra) {
        List<String> violations = new ArrayList<>();
        if (extra != null) {
            for (String item : extra) {
                if (item != null && !item.isBlank()) {
                    violations.add(item);
                }
            }
        }
        if (properties == null) {
            violations.add("配置对象为空");
            return Result.rejected(violations);
        }
        // 总开关关闭时子项不参与校验：关闭态只需保证不生效即可，避免"关了还被拦"的伪故障
        if (!properties.enabled()) {
            return Result.ok();
        }
        Set<ConstraintViolation<RagL2WriteBatchProperties>> constraintViolations = validator.validate(properties);
        for (ConstraintViolation<RagL2WriteBatchProperties> violation : constraintViolations) {
            violations.add(violation.getPropertyPath() + " " + violation.getMessage()
                    + "（实际=" + violation.getInvalidValue() + "）");
        }
        if (properties.getBatchMaxSize() > MAX_BATCH_MAX_SIZE) {
            violations.add("batchMaxSize 不能大于 " + MAX_BATCH_MAX_SIZE
                    + "（实际=" + properties.getBatchMaxSize() + "）");
        }
        if (properties.getBatchFlushThresholdMs() > MAX_BATCH_FLUSH_THRESHOLD_MS) {
            violations.add("batchFlushThresholdMs 不能大于 " + MAX_BATCH_FLUSH_THRESHOLD_MS
                    + "（实际=" + properties.getBatchFlushThresholdMs() + "）");
        }
        return violations.isEmpty() ? Result.ok() : Result.rejected(violations);
    }

    /**
     * 校验结果。
     *
     * @param valid      是否通过
     * @param violations 违规描述
     */
    public record Result(boolean valid, List<String> violations) {

        /**
         * 通过结果。
         *
         * @return 结果
         */
        public static Result ok() {
            return new Result(true, List.of());
        }

        /**
         * 拒绝结果。
         *
         * @param violations 违规描述
         * @return 结果
         */
        public static Result rejected(List<String> violations) {
            return new Result(false, List.copyOf(violations));
        }

        /**
         * 违规描述拼接（日志用）。
         *
         * @return 描述串
         */
        public String describe() {
            return String.join("；", violations);
        }
    }
}
