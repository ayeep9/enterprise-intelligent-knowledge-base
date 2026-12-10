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
 * 【P3-23】Redis 全局超时配置校验器。
 *
 * <p>只做"拒绝非法配置、保留上一版快照"，绝不让非法配置把检索链路打挂：</p>
 * <ul>
 *   <li>字段级：走 JSR380（{@code @Min/@Max}）；</li>
 *   <li>跨字段：告警阈值不得大于操作超时（否则永远不会打慢日志）、白名单数量与内容合法性；</li>
 *   <li>总开关关闭时整块跳过（允许先关开关再清理脏配置）。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagRedisGlobalTimeoutValidator {

    /** 超时阈值上限（毫秒） */
    public static final long MAX_OP_TIMEOUT_MS = RagRedisTimeoutProperties.MAX_OP_TIMEOUT_MS;

    /** 白名单数量上限 */
    public static final int MAX_EXCLUDE_KEYS = RagRedisTimeoutProperties.MAX_EXCLUDE_KEYS;

    /** JSR380 校验器 */
    private final Validator validator;

    /**
     * 校验配置。
     *
     * @param candidate 候选配置
     * @return 校验结果
     */
    public Result validate(RagRedisTimeoutProperties candidate) {
        List<String> violations = new ArrayList<>();
        if (candidate == null) {
            violations.add("配置对象为空");
            return Result.rejected(violations);
        }
        if (!candidate.isEnableGlobalTimeout()) {
            return Result.ok();
        }
        Set<ConstraintViolation<RagRedisTimeoutProperties>> fieldViolations = validator.validate(candidate);
        for (ConstraintViolation<RagRedisTimeoutProperties> violation : fieldViolations) {
            violations.add(violation.getPropertyPath() + " " + violation.getMessage()
                    + "（实际=" + violation.getInvalidValue() + "）");
        }
        if (candidate.safeLogWarnThresholdMs() > candidate.safeDefaultOpTimeoutMs()) {
            violations.add("logWarnThresholdMs 不能大于 defaultOpTimeoutMs（实际="
                    + candidate.safeLogWarnThresholdMs() + "，defaultOpTimeoutMs="
                    + candidate.safeDefaultOpTimeoutMs() + "）");
        }
        List<String> prefixes = candidate.excludeKeyPrefixes();
        if (prefixes.size() > MAX_EXCLUDE_KEYS) {
            violations.add("timeoutExcludeKeys 数量不能超过 " + MAX_EXCLUDE_KEYS + "（实际=" + prefixes.size() + "）");
        }
        for (String prefix : prefixes) {
            if (prefix.length() > 200) {
                violations.add("timeoutExcludeKeys 单项长度不能超过 200 字符（实际=" + prefix.length() + "）");
            }
        }
        return violations.isEmpty() ? Result.ok() : Result.rejected(violations);
    }

    /**
     * 校验结果。
     *
     * @param valid      是否通过
     * @param violations 违规明细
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
         * @param violations 违规明细
         * @return 结果
         */
        public static Result rejected(List<String> violations) {
            return new Result(false, violations == null ? List.of() : List.copyOf(violations));
        }

        /**
         * 违规明细单行化。
         *
         * @return 单行文本
         */
        public String describe() {
            return violations.isEmpty() ? "无" : String.join("；", violations);
        }
    }
}
