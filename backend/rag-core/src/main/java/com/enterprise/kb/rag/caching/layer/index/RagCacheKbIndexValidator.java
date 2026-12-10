package com.enterprise.kb.rag.caching.layer.index;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 【P3-31】知识库反向索引配置校验器（JSR380 + 跨字段）。
 *
 * <p>总开关关闭时整块跳过校验：关闭状态下子项写错也不该阻断启动或阻断刷新，
 * 否则"关掉一个功能"反而变成一次配置事故。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagCacheKbIndexValidator {

    /** 单库上限硬上限（与 properties 保持一致，防止绕过注解直接 set 字段）。 */
    public static final int MAX_ENTRY_PER_KB = RagCacheKbIndexProperties.MAX_ENTRY_PER_KB;

    /** 全局上限硬上限。 */
    public static final int MAX_TOTAL_SIZE = RagCacheKbIndexProperties.MAX_TOTAL_SIZE;

    /** 清理周期硬上限（毫秒）。 */
    public static final long MAX_CLEANUP_INTERVAL_MS = RagCacheKbIndexProperties.MAX_CLEANUP_INTERVAL_MS;

    private final Validator validator;

    /**
     * 校验配置对象。
     *
     * @param properties 配置对象
     * @return 校验结果
     */
    public Result validate(RagCacheKbIndexProperties properties) {
        return validate(properties, List.of());
    }

    /**
     * 校验配置对象（可追加调用方自定义的前置违规项）。
     *
     * @param properties 配置对象
     * @param extra      额外违规项（如绑定阶段的异常信息）
     * @return 校验结果
     */
    public Result validate(RagCacheKbIndexProperties properties, List<String> extra) {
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
            return violations.isEmpty() ? Result.ok() : Result.rejected(violations);
        }
        if (!properties.isEnable()) {
            // 关闭状态不校验子项：子项非法不应阻止"把功能关掉"这件事生效
            return violations.isEmpty() ? Result.ok() : Result.rejected(violations);
        }
        Set<ConstraintViolation<RagCacheKbIndexProperties>> beanViolations = validator.validate(properties);
        for (ConstraintViolation<RagCacheKbIndexProperties> violation : beanViolations) {
            violations.add(violation.getPropertyPath() + " " + violation.getMessage()
                    + "（实际=" + violation.getInvalidValue() + "）");
        }
        if (properties.getIndexMaxEntryPerKb() > MAX_ENTRY_PER_KB) {
            violations.add("indexMaxEntryPerKb 不能大于 " + MAX_ENTRY_PER_KB
                    + "（实际=" + properties.getIndexMaxEntryPerKb() + "）");
        }
        if (properties.getIndexTotalMaxSize() > MAX_TOTAL_SIZE) {
            violations.add("indexTotalMaxSize 不能大于 " + MAX_TOTAL_SIZE
                    + "（实际=" + properties.getIndexTotalMaxSize() + "）");
        }
        if (properties.getIndexCleanupIntervalMs() > MAX_CLEANUP_INTERVAL_MS) {
            violations.add("indexCleanupIntervalMs 不能大于 " + MAX_CLEANUP_INTERVAL_MS
                    + "（实际=" + properties.getIndexCleanupIntervalMs() + "）");
        }
        // 跨字段：全局上限必须能容纳单个知识库的上限，否则单库永远放不满、索引形同虚设
        int perKb = properties.getIndexMaxEntryPerKb();
        int total = properties.getIndexTotalMaxSize();
        if (perKb > 0 && total > 0 && total < perKb) {
            violations.add("indexTotalMaxSize 不能小于 indexMaxEntryPerKb（实际=" + total + " < " + perKb + "）");
        }
        return violations.isEmpty() ? Result.ok() : Result.rejected(violations);
    }

    /**
     * 校验结果。
     *
     * @param valid      是否通过
     * @param violations 违规描述列表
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
         * @param violations 违规描述
         * @return 结果
         */
        public static Result rejected(List<String> violations) {
            return new Result(false, violations == null ? List.of() : List.copyOf(violations));
        }

        /**
         * 拼接违规描述（日志用）。
         *
         * @return 以中文分号连接的描述
         */
        public String describe() {
            return violations == null || violations.isEmpty() ? "-" : String.join("；", violations);
        }
    }
}
