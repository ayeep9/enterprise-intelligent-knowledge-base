package com.enterprise.kb.rag.rerank.strategy;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 【P3-18】重排配置校验器：热刷新推送进来的候选配置，先过这一关。
 *
 * <p><b>校验分两层</b>：</p>
 * <ol>
 *     <li>JSR380 注解校验（{@link RerankProperties} 字段上的 {@code @DecimalMin/@Max}、{@code @Min}），
 *         负责"单字段取值范围"；</li>
 *     <li>跨字段规则，负责单字段注解表达不了的东西：策略码值必须可识别、三路权重不能全 0。</li>
 * </ol>
 *
 * <p><b>为什么不在 {@code RerankProperties} 上加 {@code @Validated}</b>：
 * 那样一旦 Nacos 推来非法配置，Spring 重新绑定该 Bean 时会直接抛异常，而
 * {@code @RefreshScope} 代理<b>每次解析都会重试创建</b>，等于每条检索请求都失败。
 * 把校验放在这里、由 {@link RerankConfigService} 决定"采纳还是保留旧快照"，
 * 才满足"非法配置不生效、旧配置继续服务"的要求。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RerankConfigValidator {

    /** 三路权重之和下界：恰好为 0 表示"没有任何信息量"，等价于配置错误 */
    private static final double WEIGHT_SUM_MIN = 0D;

    private final Validator validator;

    /**
     * 校验候选配置。
     *
     * @param candidate 候选配置（可为 null，视为非法）
     * @return 校验结果（永不为 null）
     */
    public Result validate(RerankProperties candidate) {
        if (candidate == null) {
            return Result.rejected(List.of("配置为空（绑定失败）"));
        }
        List<String> violations = new ArrayList<>();

        Set<ConstraintViolation<RerankProperties>> constraintViolations = validator.validate(candidate);
        for (ConstraintViolation<RerankProperties> violation : constraintViolations) {
            violations.add(violation.getPropertyPath() + " " + violation.getMessage()
                    + "（实际=" + violation.getInvalidValue() + "）");
        }

        // 策略码值必须是已知值：未知串不能被 fromCode 静默降级成 none，
        // 否则运维以为"切到模型重排了"，实际跑的是关闭重排
        if (candidate.isEnabled() && !isKnownStrategy(candidate.getStrategy())) {
            violations.add("strategy 未知取值（实际=" + candidate.getStrategy()
                    + "，允许 none|score_weight|model_rerank）");
        }

        double weightSum = candidate.getVectorWeight() + candidate.getKeywordWeight() + candidate.getRrfWeight();
        if (weightSum <= WEIGHT_SUM_MIN) {
            violations.add("三路权重之和必须大于 0（实际=" + weightSum + "）");
        }

        if (violations.isEmpty()) {
            return Result.ok();
        }
        return Result.rejected(violations);
    }

    /**
     * 策略码值是否可识别（同时匹配 code 与枚举名，忽略大小写）。
     *
     * @param code 配置值
     * @return true=已知策略
     */
    private boolean isKnownStrategy(String code) {
        return RerankStrategy.fromCode(code) != RerankStrategy.NONE
                || RerankStrategy.NONE.getCode().equalsIgnoreCase(code == null ? "" : code.trim());
    }

    /**
     * 校验结果。
     *
     * @param valid      是否通过
     * @param violations 违规明细（通过时为空列表）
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
         * 不通过。
         *
         * @param violations 违规明细
         * @return 结果
         */
        public static Result rejected(List<String> violations) {
            return new Result(false, violations == null ? List.of() : List.copyOf(violations));
        }
    }
}
