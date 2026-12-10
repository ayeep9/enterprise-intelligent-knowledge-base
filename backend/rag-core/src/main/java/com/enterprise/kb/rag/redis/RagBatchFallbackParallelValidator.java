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
 * 【P3-27】并发兜底配置校验器。
 *
 * <p>校验分三层（与 P3-25 / P3-26 一致）：</p>
 * <ol>
 *   <li><b>总开关关闭即整块跳过</b>：避免"关掉功能却因残留脏值拒绝刷新"；</li>
 *   <li><b>字段级</b>：JSR380（线程数 / 队列容量 / 等待时长 / 许可数范围）；</li>
 *   <li><b>跨字段</b>：核心线程数不得大于最大线程数（否则 {@code ThreadPoolExecutor} 直接抛
 *       {@link IllegalArgumentException}）、并发许可不得大于最大线程数（否则许可永远发不满）。</li>
 * </ol>
 *
 * <p>校验只负责"能不能用"，不负责"怎么降级"：拒绝生效由 {@link RagBatchFallbackParallelService}
 * 保留上一版快照完成。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagBatchFallbackParallelValidator {

    /** 核心线程数上限 */
    public static final int MAX_CORE_POOL_SIZE = RagBatchFallbackParallelProperties.MAX_CORE_POOL_SIZE;

    /** 最大线程数上限 */
    public static final int MAX_MAX_POOL_SIZE = RagBatchFallbackParallelProperties.MAX_MAX_POOL_SIZE;

    /** 队列容量上限 */
    public static final int MAX_QUEUE_CAPACITY = RagBatchFallbackParallelProperties.MAX_QUEUE_CAPACITY;

    /** 优雅关闭等待上限（秒） */
    public static final int MAX_AWAIT_TERMINATION_SECONDS =
            RagBatchFallbackParallelProperties.MAX_AWAIT_TERMINATION_SECONDS;

    /** 并发许可上限 */
    public static final int MAX_PERMIT_MAX_CONCURRENT = RagBatchFallbackParallelProperties.MAX_PERMIT_MAX_CONCURRENT;

    /** JSR380 校验器 */
    private final Validator validator;

    /**
     * 校验配置。
     *
     * @param properties 配置（允许 null）
     * @return 校验结果
     */
    public Result validate(RagBatchFallbackParallelProperties properties) {
        return validate(properties, List.of());
    }

    /**
     * 校验配置（带外部补充的违规项）。
     *
     * @param properties 配置
     * @param extra      额外的违规说明（绑定异常等）
     * @return 校验结果
     */
    public Result validate(RagBatchFallbackParallelProperties properties, List<String> extra) {
        List<String> violations = new ArrayList<>();
        if (extra != null) {
            violations.addAll(extra);
        }
        if (properties == null) {
            violations.add("配置对象为 null");
            return new Result(false, violations);
        }
        if (!properties.enabled()) {
            return new Result(violations.isEmpty(), violations);
        }
        try {
            Set<ConstraintViolation<RagBatchFallbackParallelProperties>> found = validator.validate(properties);
            for (ConstraintViolation<RagBatchFallbackParallelProperties> violation : found) {
                violations.add(violation.getPropertyPath() + " " + violation.getMessage()
                        + "（实际=" + violation.getInvalidValue() + "）");
            }
        } catch (RuntimeException exception) {
            violations.add("配置校验执行异常：" + exception.getMessage());
        }
        if (properties.getCorePoolSize() > properties.getMaxPoolSize()) {
            violations.add("corePoolSize 不能大于 maxPoolSize（实际="
                    + properties.getCorePoolSize() + " > " + properties.getMaxPoolSize() + "）");
        }
        if (properties.getPermitMaxConcurrent() > properties.getMaxPoolSize()) {
            violations.add("permitMaxConcurrent 不能大于 maxPoolSize（实际="
                    + properties.getPermitMaxConcurrent() + " > " + properties.getMaxPoolSize() + "）");
        }
        return new Result(violations.isEmpty(), violations);
    }

    /**
     * 校验结果。
     *
     * @param valid      是否通过
     * @param violations 违规说明（未通过时非空）
     */
    public record Result(boolean valid, List<String> violations) {

        /**
         * 通过。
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
            return new Result(false, violations == null ? List.of() : violations);
        }

        /**
         * 违规说明拼接（日志用）。
         *
         * @return 文本
         */
        public String describe() {
            return violations == null || violations.isEmpty() ? "-" : String.join("；", violations);
        }
    }
}
