package com.enterprise.kb.rag.redis;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 【P3-25】写 pipeline 配置校验器。
 *
 * <p>分成「字段级（JSR380）」+「跨字段」两层：字段级复用 properties 上的注解，
 * 跨字段负责"上限必须不小于阈值""白名单条数/单条长度"这类注解表达不了的规则。</p>
 *
 * <p>失败语义：**整批拒绝 + 保留上一版快照**，不做"部分接受"。原因是一组写侧参数互相耦合
 * （阈值 20 但上限 5 会让队列永远攒不满），部分接受等于制造一个看似生效实则不工作的中间态。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagRedisWriteValidator {

    /** 阈值上限 */
    public static final int MAX_WRITE_BATCH_THRESHOLD = 500;

    /** 单批上限 */
    public static final int MAX_WRITE_BATCH_SIZE_LIMIT = 1000;

    /** 刷写预算上限（5s） */
    public static final long MAX_WRITE_FLUSH_DELAY_NANOS = 5_000_000_000L;

    /** 排除前缀数量上限 */
    public static final int MAX_EXCLUDE_KEYS = 200;

    /** 排除前缀单项长度上限 */
    public static final int MAX_EXCLUDE_KEY_LENGTH = 200;

    /** JSR380 校验器 */
    private final Validator validator;

    /**
     * 校验候选配置。
     *
     * @param candidate 候选配置
     * @return 结果
     */
    public Result validate(RagRedisWriteProperties candidate) {
        List<String> violations = new ArrayList<>();
        validate(candidate, violations);
        return violations.isEmpty() ? Result.ok() : Result.rejected(violations);
    }

    /**
     * 校验并追加违规项（供组合校验调用）。
     *
     * @param candidate  候选配置
     * @param violations 违规收集器
     */
    public void validate(RagRedisWriteProperties candidate, List<String> violations) {
        if (candidate == null) {
            violations.add("写 pipeline 配置不能为空");
            return;
        }
        if (!candidate.isEnableWritePipeline()) {
            // 总开关关闭时允许子项留脏值：先关再清是运维的常规操作顺序
            return;
        }
        Set<ConstraintViolation<RagRedisWriteProperties>> fieldViolations = validator.validate(candidate);
        for (ConstraintViolation<RagRedisWriteProperties> violation : fieldViolations) {
            violations.add(violation.getPropertyPath() + " " + violation.getMessage()
                    + "（实际=" + violation.getInvalidValue() + "）");
        }
        if (candidate.getWriteBatchThreshold() > MAX_WRITE_BATCH_THRESHOLD) {
            violations.add("writeBatchThreshold 不能大于 " + MAX_WRITE_BATCH_THRESHOLD
                    + "（实际=" + candidate.getWriteBatchThreshold() + "）");
        }
        if (candidate.getMaxWriteBatchSize() > MAX_WRITE_BATCH_SIZE_LIMIT) {
            violations.add("maxWriteBatchSize 不能大于 " + MAX_WRITE_BATCH_SIZE_LIMIT
                    + "（实际=" + candidate.getMaxWriteBatchSize() + "）");
        }
        if (candidate.getMaxWriteBatchSize() < candidate.getWriteBatchThreshold()) {
            violations.add("maxWriteBatchSize 必须大于等于 writeBatchThreshold（实际="
                    + candidate.getMaxWriteBatchSize() + "，阈值=" + candidate.getWriteBatchThreshold() + "）");
        }
        if (candidate.getWriteFlushDelayNanos() > MAX_WRITE_FLUSH_DELAY_NANOS) {
            violations.add("writeFlushDelayNanos 不能大于 " + MAX_WRITE_FLUSH_DELAY_NANOS
                    + "（实际=" + candidate.getWriteFlushDelayNanos() + "）");
        }
        validateExcludeKeys(candidate.getWriteExcludeKeys(), violations);
    }

    /**
     * 校验排除前缀列表。
     *
     * @param keys       前缀列表
     * @param violations 违规收集器
     */
    private void validateExcludeKeys(List<String> keys, List<String> violations) {
        if (keys == null || keys.isEmpty()) {
            return;
        }
        long distinct = new LinkedHashSet<>(keys).size();
        if (distinct > MAX_EXCLUDE_KEYS) {
            violations.add("writeExcludeKeys 数量不能超过 " + MAX_EXCLUDE_KEYS + "（实际=" + distinct + "）");
        }
        for (String key : keys) {
            if (key == null) {
                violations.add("writeExcludeKeys 不能包含空项");
                continue;
            }
            if (key.length() > MAX_EXCLUDE_KEY_LENGTH) {
                violations.add("writeExcludeKeys 单项长度不能超过 " + MAX_EXCLUDE_KEY_LENGTH
                        + "（实际=" + key.length() + "）");
            }
        }
    }

    /**
     * 校验结果。
     *
     * @param valid      是否合法
     * @param violations 违规说明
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
         * 拒绝。
         *
         * @param violations 违规说明
         * @return 结果
         */
        public static Result rejected(List<String> violations) {
            return new Result(false, violations == null ? List.of() : List.copyOf(violations));
        }

        /**
         * 单行描述。
         *
         * @return 描述
         */
        public String describe() {
            return String.join("；", violations);
        }
    }
}
