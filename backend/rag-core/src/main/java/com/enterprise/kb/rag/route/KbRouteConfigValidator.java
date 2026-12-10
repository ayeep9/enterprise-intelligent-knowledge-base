package com.enterprise.kb.rag.route;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 【P3-19】知识库路由配置校验器：JSR380 字段校验 + 业务跨字段规则。
 *
 * <p>校验失败的处理方是 {@link KbRouteConfigService}——<b>保留上一份有效快照</b>，
 * 路由绝不因为一次手抖的推送而进入"不可用"状态。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class KbRouteConfigValidator {

    /** 优先级序列最大长度（超过视为配置错误：串行链路不可能跑完这么多库） */
    private static final int MAX_PRIORITY_SIZE = 50;

    /** 单库超时上限（毫秒） */
    private static final long MAX_ROUTE_PER_KB_TIMEOUT_MS = 60_000L;

    /** 最大路由层数上限 */
    private static final int MAX_ROUTE_DEPTH_LIMIT = 10;

    private final Validator validator;

    /**
     * 构造器。
     *
     * @param validator JSR380 校验器
     */
    public KbRouteConfigValidator(Validator validator) {
        this.validator = validator;
    }

    /**
     * 校验候选配置。
     *
     * @param candidate 候选配置（可为 null）
     * @return 校验结果
     */
    public Result validate(KbRouteProperties candidate) {
        if (candidate == null) {
            return Result.rejected(List.of("路由配置为 null"));
        }
        List<String> violations = new ArrayList<>();
        Set<ConstraintViolation<KbRouteProperties>> fieldViolations = validator.validate(candidate);
        for (ConstraintViolation<KbRouteProperties> violation : fieldViolations) {
            violations.add(violation.getPropertyPath() + " " + violation.getMessage()
                    + "（实际=" + violation.getInvalidValue() + "）");
        }

        // ① 模式必须可识别（否则 fromCode 会静默回落成 parallel，让运维误以为"已切串行"）
        if (!KbRouteMode.isKnown(candidate.getMode())) {
            violations.add("mode 未知取值（实际=" + candidate.getMode()
                    + "，允许 parallel|priority_sequence）");
        }

        // ② 优先级序列：非空、kbId 为正、不重复、长度受限
        List<Long> order = candidate.priorityOrder();
        if (candidate.effectiveMode() == KbRouteMode.PRIORITY_SEQUENCE && order.isEmpty()) {
            violations.add("priorityKbOrder 在串行路由模式下不能为空");
        }
        if (order.size() > MAX_PRIORITY_SIZE) {
            violations.add("priorityKbOrder 长度超限（实际=" + order.size() + "，上限=" + MAX_PRIORITY_SIZE + "）");
        }
        // 列表完整性（重复/非法 kbId）与模式无关：并行模式下留着一份坏列表，
        // 等哪天切成串行就会立刻炸掉，不如在写入时就拒掉
        Set<Long> seen = new HashSet<>();
        // 用原始列表而不是 priorityOrder()：后者会把 null 过滤掉，导致"配了个 null"这种
        // 明显错误被静默吞掉，运维在 Nacos 里看到的和实际生效的就不一致了
        List<Long> raw = candidate.getPriorityKbOrder();
        if (raw != null) {
            for (Long kbId : raw) {
                if (kbId == null || kbId <= 0L) {
                    violations.add("priorityKbOrder 含非法 kbId（实际=" + kbId + "）");
                } else if (!seen.add(kbId)) {
                    violations.add("priorityKbOrder 存在重复 kbId（实际=" + kbId + "）");
                }
            }
        }

        // ③ 数值域（不依赖注解，便于单测直接构造载体时也能拦住）
        if (candidate.getMinValidChunkCount() < 0) {
            violations.add("minValidChunkCount 不能为负（实际=" + candidate.getMinValidChunkCount() + "）");
        }
        if (candidate.getRoutePerKbTimeoutMs() <= 0 || candidate.getRoutePerKbTimeoutMs() > MAX_ROUTE_PER_KB_TIMEOUT_MS) {
            violations.add("routePerKbTimeoutMs 必须在 1~" + MAX_ROUTE_PER_KB_TIMEOUT_MS
                    + " 毫秒之间（实际=" + candidate.getRoutePerKbTimeoutMs() + "）");
        }
        if (candidate.getMaxRouteDepth() <= 0 || candidate.getMaxRouteDepth() > MAX_ROUTE_DEPTH_LIMIT) {
            violations.add("maxRouteDepth 必须在 1~" + MAX_ROUTE_DEPTH_LIMIT
                    + " 之间（实际=" + candidate.getMaxRouteDepth() + "）");
        }

        return violations.isEmpty() ? Result.ok() : Result.rejected(violations);
    }

    /**
     * 校验结果。
     *
     * @param valid      是否通过
     * @param violations 违规明细（通过时为空）
     * @author 企业智能知识库项目组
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
            return new Result(false, List.copyOf(violations));
        }
    }
}
