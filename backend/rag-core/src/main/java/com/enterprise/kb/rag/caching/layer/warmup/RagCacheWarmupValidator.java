package com.enterprise.kb.rag.caching.layer.warmup;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 【P3-32】预热配置校验器（JSR380 + 跨字段）。
 *
 * <p>设计要点：
 * <ul>
 *   <li>总开关关闭时<b>整块跳过</b>：关掉功能不该被非法子项阻断，否则改错一个数字就无法关功能；</li>
 *   <li>违规串统一格式 {@code <path> <message>（实际=<value>）}，便于直接贴到 WARN 日志里定位；</li>
 *   <li>跨字段规则（{@code maxPoolSize >= corePoolSize}、倍率区间）在 JSR380 之外单独判，
 *       因为 JSR380 的单字段注解表达不了“字段之间”的约束。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagCacheWarmupValidator {

    private final Validator validator;

    /**
     * 校验配置。
     *
     * @param properties 待校验配置
     * @return 校验结果
     */
    public Result validate(RagCacheWarmupProperties properties) {
        return validate(properties, List.of());
    }

    /**
     * 校验配置（带额外违规项，便于调用方补充上下文）。
     *
     * @param properties 待校验配置
     * @param extra      额外违规文案
     * @return 校验结果
     */
    public Result validate(RagCacheWarmupProperties properties, List<String> extra) {
        List<String> violations = new ArrayList<>();
        if (extra != null) {
            violations.addAll(extra);
        }
        if (properties == null) {
            violations.add("配置为空");
            return Result.rejected(violations);
        }
        if (!properties.enabled()) {
            // 关闭态：不校验子项，保证“先关功能再收尾”永远可行
            return Result.ok();
        }
        for (ConstraintViolation<RagCacheWarmupProperties> violation : validator.validate(properties)) {
            violations.add(violation.getPropertyPath() + " " + violation.getMessage()
                    + "（实际=" + violation.getInvalidValue() + "）");
        }
        int core = properties.getWarmupCorePoolSize();
        int max = properties.getWarmupMaxPoolSize();
        if (max < core) {
            violations.add("warmupMaxPoolSize 不能小于 warmupCorePoolSize（实际=" + max + " < " + core + "）");
        }
        double ratio = properties.getWarmupExpireRatio();
        if (Double.isNaN(ratio) || ratio < RagCacheWarmupProperties.MIN_EXPIRE_RATIO
                || ratio > RagCacheWarmupProperties.MAX_EXPIRE_RATIO) {
            violations.add("warmupExpireRatio 必须在 0.1~1.0 之间（实际=" + ratio + "）");
        }
        return violations.isEmpty() ? Result.ok() : Result.rejected(violations);
    }

    /**
     * 校验结果。
     *
     * @param valid      是否通过
     * @param violations 违规文案
     */
    public record Result(boolean valid, List<String> violations) {

        /** 构造通过结果。 */
        public static Result ok() {
            return new Result(true, List.of());
        }

        /** 构造拒绝结果。 */
        public static Result rejected(List<String> violations) {
            return new Result(false, violations == null ? List.of() : List.copyOf(violations));
        }

        /** 是否被拒绝。 */
        public boolean rejected() {
            return !valid;
        }

        /** 违规文案拼接（{@code ；} 连接），用于 WARN 日志。 */
        public String describe() {
            return violations.isEmpty() ? "-" : String.join("；", violations);
        }
    }
}
