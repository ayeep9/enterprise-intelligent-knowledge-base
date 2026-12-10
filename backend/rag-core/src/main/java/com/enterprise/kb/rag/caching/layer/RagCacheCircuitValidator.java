package com.enterprise.kb.rag.caching.layer;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 【P3-22】Redis 依赖熔断配置校验器（JSR380 字段级 + 跨字段规则）。
 *
 * <p><b>为什么独立成类</b>：熔断参数有一组自己的跨字段约束（半开等待必须比单次超时大、
 * 试探数不能超过失败阈值太多），把它们和缓存分层规则混在一起会让
 * {@link RagCacheConfigValidator} 越来越难读。</p>
 *
 * <p><b>为什么同时提供静态入口</b>：{@link RagCacheConfigValidator} 的构造器只有
 * {@code Validator} 一个参数（存量 500+ 用例直接 {@code new RagCacheConfigValidator(validator)}，
 * 一行都不许改），因此不能把本类作为构造器依赖塞进去。这里提供
 * {@link #check(RagCacheLayerProperties, Validator, List)} 静态入口，让
 * {@link RagCacheConfigValidator} 复用同一套规则而不改变自身签名。</p>
 *
 * <p><b>总开关关闭时跳过全部熔断校验</b>：与 P3-21 防护子项同样的理由——关掉功能就必须允许运维
 * 先把开关推下去、再清理非法子配置，否则"Nacos 推错一个字段 → 永远改不回来"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagCacheCircuitValidator {

    /** 失败阈值上限：再高就等于"永不熔断"，失去隔离意义 */
    public static final int MAX_FAILURE_THRESHOLD = 1000;

    /** 半开等待上限：10 分钟 */
    public static final long MAX_RESET_WAIT_MS = 600_000L;

    /** 单次操作超时上限：60 秒（超过这个值还不如让请求直接失败） */
    public static final long MAX_SLOW_TIMEOUT_MS = 60_000L;

    /** 半开试探请求数上限 */
    public static final int MAX_HALF_OPEN_TEST_COUNT = 100;

    private final Validator validator;

    /**
     * 判断字段是否属于"熔断"子配置（用于总开关关闭时跳过字段级校验）。
     *
     * @param path 字段路径
     * @return true=属于熔断子配置
     */
    public static boolean isCircuitField(String path) {
        if (path == null) {
            return false;
        }
        return path.startsWith("redisCircuit") || path.equals("failureThreshold")
                || path.equals("resetWaitMs") || path.equals("slowTimeoutMs")
                || path.equals("halfOpenTestCount");
    }

    /**
     * 校验熔断配置。
     *
     * @param candidate 候选配置
     * @return 校验结果
     */
    public Result validate(RagCacheLayerProperties candidate) {
        if (candidate == null) {
            return Result.rejected(List.of("配置对象为空"));
        }
        List<String> violations = new ArrayList<>();
        check(candidate, validator, violations);
        return violations.isEmpty() ? Result.ok() : Result.rejected(violations);
    }

    /**
     * 校验熔断配置并把违规追加到给定清单（静态入口，供 {@link RagCacheConfigValidator} 复用）。
     *
     * @param candidate  候选配置
     * @param validator  JSR380 校验器
     * @param violations 违规清单（追加写）
     */
    public static void check(RagCacheLayerProperties candidate, Validator validator, List<String> violations) {
        if (candidate == null || violations == null) {
            return;
        }
        if (!candidate.isRedisCircuitEnable()) {
            // 熔断关闭：子项不生效，整块跳过（含字段级注解）
            return;
        }
        if (validator != null) {
            Set<ConstraintViolation<RagCacheLayerProperties>> fieldViolations = validator.validate(candidate);
            for (ConstraintViolation<RagCacheLayerProperties> violation : fieldViolations) {
                String path = violation.getPropertyPath().toString();
                if (!isCircuitField(path)) {
                    continue;
                }
                violations.add(path + " " + violation.getMessage()
                        + "（实际=" + violation.getInvalidValue() + "）");
            }
        }
        int threshold = candidate.getFailureThreshold();
        long resetWaitMs = candidate.getResetWaitMs();
        long slowTimeoutMs = candidate.getSlowTimeoutMs();
        int testCount = candidate.getHalfOpenTestCount();
        if (threshold <= 0) {
            violations.add("failureThreshold 必须大于 0（实际=" + threshold + "）");
        } else if (threshold > MAX_FAILURE_THRESHOLD) {
            violations.add("failureThreshold 超过上限（实际=" + threshold
                    + "，上限=" + MAX_FAILURE_THRESHOLD + "）");
        }
        if (resetWaitMs <= 0) {
            violations.add("resetWaitMs 必须大于 0（实际=" + resetWaitMs + "）");
        } else if (resetWaitMs > MAX_RESET_WAIT_MS) {
            violations.add("resetWaitMs 超过上限（实际=" + resetWaitMs
                    + "，上限=" + MAX_RESET_WAIT_MS + "）");
        }
        if (slowTimeoutMs <= 0) {
            violations.add("slowTimeoutMs 必须大于 0（实际=" + slowTimeoutMs + "）");
        } else if (slowTimeoutMs > MAX_SLOW_TIMEOUT_MS) {
            violations.add("slowTimeoutMs 超过上限（实际=" + slowTimeoutMs
                    + "，上限=" + MAX_SLOW_TIMEOUT_MS + "）");
        }
        if (testCount <= 0) {
            violations.add("halfOpenTestCount 必须大于 0（实际=" + testCount + "）");
        } else if (testCount > MAX_HALF_OPEN_TEST_COUNT) {
            violations.add("halfOpenTestCount 超过上限（实际=" + testCount
                    + "，上限=" + MAX_HALF_OPEN_TEST_COUNT + "）");
        }
        if (resetWaitMs > 0 && slowTimeoutMs > 0 && resetWaitMs <= slowTimeoutMs) {
            // 跨字段：半开等待必须显著大于单次超时，否则 OPEN 期间的失败请求还没判完就又被放进来
            violations.add("resetWaitMs 必须大于 slowTimeoutMs（实际 resetWaitMs=" + resetWaitMs
                    + "，slowTimeoutMs=" + slowTimeoutMs + "）");
        }
        if (testCount > threshold && threshold > 0) {
            // 只提示不拒绝：试探数大于阈值属于"更容易重新判死"，是合理调优，不算错误
            log.warn("【P3-22】半开试探数大于失败阈值，熔断会更容易重新打开 | halfOpenTestCount={} | threshold={}",
                    testCount, threshold);
        }
    }

    /**
     * 校验结果。
     *
     * @param valid      是否通过
     * @param violations 违规清单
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
         * @param violations 违规清单
         * @return 结果
         */
        public static Result rejected(List<String> violations) {
            return new Result(false, violations == null ? List.of() : List.copyOf(violations));
        }

        /**
         * 违规明细单行化（日志用）。
         *
         * @return 单行文本
         */
        public String describe() {
            return violations.stream().filter(Objects::nonNull).reduce((a, b) -> a + "; " + b).orElse("");
        }
    }
}
