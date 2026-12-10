package com.enterprise.kb.rag.caching.layer;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/**
 * 【P3-29】读时被动修复配置校验器。
 *
 * <p>校验策略（沿 P3-25~P3-28 的既定口径）：</p>
 * <ul>
 *   <li>总开关关闭时整块跳过子项校验——关掉的功能不该因为残留子项写错而拦住启动；</li>
 *   <li>违规项输出统一格式 {@code <path> <message>（实际=<value>）}，便于在 WARN 日志里直接定位；</li>
 *   <li>跨字段规则单独判定，与 JSR380 单字段规则分开，避免"改了一个字段连带误报"。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagCacheReadRepairValidator {

    /** 单请求修复条数上限的硬上限 */
    private static final int MAX_REPAIR_BATCH_MAX = RagCacheReadRepairProperties.MAX_REPAIR_BATCH_MAX;

    /** 提前刷出时长的硬上限（毫秒） */
    private static final long MAX_REPAIR_FLUSH_THRESHOLD_MS =
            RagCacheReadRepairProperties.MAX_REPAIR_FLUSH_THRESHOLD_MS;

    /** JSR380 校验器 */
    private final Validator validator;

    /**
     * 校验一份配置。
     *
     * @param properties 待校验配置（null 视为非法）
     * @return 校验结果
     */
    public Result validate(RagCacheReadRepairProperties properties) {
        return validate(properties, List.of());
    }

    /**
     * 校验一份配置（附加外部违规项，例如"来自 Nacos 的原始文本无法解析"）。
     *
     * @param properties 待校验配置
     * @param extra      附加违规项
     * @return 校验结果
     */
    public Result validate(RagCacheReadRepairProperties properties, List<String> extra) {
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
            return new Result(false, violations);
        }
        if (!properties.enabled()) {
            // 关闭态：不做子项校验（与 P3-25 起各配置组保持一致）
            return new Result(violations.isEmpty(), violations);
        }
        Set<ConstraintViolation<RagCacheReadRepairProperties>> beans = validator.validate(properties);
        beans.stream()
                .sorted(Comparator.comparing(v -> v.getPropertyPath().toString()))
                .forEach(v -> violations.add(v.getPropertyPath() + " " + v.getMessage()
                        + "（实际=" + v.getInvalidValue() + "）"));
        if (properties.getRepairBatchMax() > MAX_REPAIR_BATCH_MAX) {
            violations.add("repairBatchMax 不能大于 " + MAX_REPAIR_BATCH_MAX
                    + "（实际=" + properties.getRepairBatchMax() + "）");
        }
        if (properties.getRepairFlushThresholdMs() > MAX_REPAIR_FLUSH_THRESHOLD_MS) {
            violations.add("repairFlushThresholdMs 不能大于 " + MAX_REPAIR_FLUSH_THRESHOLD_MS
                    + "（实际=" + properties.getRepairFlushThresholdMs() + "）");
        }
        return new Result(violations.isEmpty(), violations);
    }

    /**
     * 校验结果。
     *
     * @param valid      是否合法
     * @param violations 违规项
     */
    public record Result(boolean valid, List<String> violations) {

        /**
         * 合法结果。
         *
         * @return 结果
         */
        public static Result ok() {
            return new Result(true, List.of());
        }

        /**
         * 非法结果。
         *
         * @param violations 违规项
         * @return 结果
         */
        public static Result rejected(List<String> violations) {
            return new Result(false, violations);
        }

        /**
         * 违规项拼成一行（日志用）。
         *
         * @return 一行描述
         */
        public String describe() {
            if (violations == null || violations.isEmpty()) {
                return "-";
            }
            return String.join("；", violations);
        }
    }
}
