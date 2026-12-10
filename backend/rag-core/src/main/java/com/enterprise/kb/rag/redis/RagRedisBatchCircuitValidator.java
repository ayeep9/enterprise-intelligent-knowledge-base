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
 * 【P3-26】批量 pipeline 熔断配置校验器。
 *
 * <p>校验分三层，与 P3-25 一致：</p>
 * <ol>
 *   <li><b>总开关关闭即整块跳过</b>：此时子项不参与校验，避免"关掉功能却因残留脏值拒绝刷新"；</li>
 *   <li><b>字段级</b>：JSR380（阈值 / 窗口 / 等待时长 / 试探数的范围）；</li>
 *   <li><b>跨字段</b>：半开试探数不得大于失败阈值（否则永远攒不够成功数，熔断器只能靠人工复位）。</li>
 * </ol>
 *
 * <p>校验只负责"能不能用"，不负责"怎么降级"：拒绝生效由
 * {@link RagRedisBatchCircuitService} 保留上一版快照完成。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagRedisBatchCircuitValidator {

    /** 失败阈值上限 */
    public static final int MAX_FAIL_THRESHOLD = RagRedisBatchCircuitProperties.MAX_FAIL_THRESHOLD;

    /** 窗口上限（秒） */
    public static final int MAX_WINDOW_SECONDS = RagRedisBatchCircuitProperties.MAX_WINDOW_SECONDS;

    /** 熔断等待上限（秒） */
    public static final int MAX_OPEN_TIMEOUT_SECONDS = RagRedisBatchCircuitProperties.MAX_OPEN_TIMEOUT_SECONDS;

    /** 半开试探上限 */
    public static final int MAX_HALF_OPEN_TEST_COUNT = RagRedisBatchCircuitProperties.MAX_HALF_OPEN_TEST_COUNT;

    /** JSR380 校验器 */
    private final Validator validator;

    /**
     * 校验配置。
     *
     * @param properties 配置（允许 null）
     * @return 校验结果
     */
    public Result validate(RagRedisBatchCircuitProperties properties) {
        return validate(properties, List.of());
    }

    /**
     * 校验配置（带外部补充的违规项）。
     *
     * @param properties 配置
     * @param extra      额外的违规说明（绑定异常等）
     * @return 校验结果
     */
    public Result validate(RagRedisBatchCircuitProperties properties, List<String> extra) {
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
            Set<ConstraintViolation<RagRedisBatchCircuitProperties>> violationsFound = validator.validate(properties);
            for (ConstraintViolation<RagRedisBatchCircuitProperties> violation : violationsFound) {
                violations.add(violation.getPropertyPath() + " " + violation.getMessage()
                        + "（实际=" + violation.getInvalidValue() + "）");
            }
        } catch (RuntimeException exception) {
            violations.add("配置校验执行异常：" + exception.getMessage());
        }
        if (properties.getBatchHalfOpenTestCount() > properties.safeFailThreshold()) {
            violations.add("batchHalfOpenTestCount 不能大于 batchFailThreshold（实际="
                    + properties.getBatchHalfOpenTestCount() + " > " + properties.getBatchFailThreshold() + "）");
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
