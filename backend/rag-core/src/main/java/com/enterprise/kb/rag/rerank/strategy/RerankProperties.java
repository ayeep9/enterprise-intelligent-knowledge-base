package com.enterprise.kb.rag.rerank.strategy;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.cloud.context.config.annotation.RefreshScope;
import org.springframework.stereotype.Component;

/**
 * 【P3-17】多策略重排配置，对应 {@code kb.rag.rerank-strategy.*}。
 *
 * <pre>
 * kb:
 *   rag:
 *     rerank-strategy:
 *       enabled: false                 # 总开关（默认关闭=行为等价 P3-16）
 *       strategy: none                 # none | score_weight | model_rerank
 *       model-timeout-ms: 1500         # 模型重排独立超时（超时降级为分数加权）
 *       vector-weight: 0.5             # 向量分权重（score_weight 策略）
 *       keyword-weight: 0.3            # BM25 分权重
 *       rrf-weight: 0.2                # RRF 融合分权重
 *       max-rerank-top-n: 20           # 送入重排的候选上限（防 OOM）
 *       model-batch-size: 16           # 模型重排单批文本对数
 * </pre>
 *
 * <p><b>为什么不复用 {@code kb.rag.rerank.*}</b>：那是 P3-03 的"远程 rerank 后置步骤"，
 * 有独立的开关/候选数/超时语义。P3-17 是"融合之后按策略重排"的新层，两者可以共存也可以各自关闭，
 * 共用一个前缀会让"到底是谁的超时生效"变得不可推理。模型调用的 endpoint/model/api-key
 * 仍然复用 P3-03 的配置与原生 {@code RestClient} 客户端，避免重复配置与额外 SDK。</p>
 *
 * <p><b>非法值兜底</b>：所有取值方法都做边界收敛，宁可退化成默认值也不抛异常——
 * 配置写错的后果只能是"重排效果不符合预期"，不能是"检索不可用"。</p>
 *
 * <p><b>P3-18 热刷新</b>：本类加了 {@code @RefreshScope}，Nacos 推送后 Spring 会重新绑定；
 * 但检索链路<b>不直接读这个可变 Bean</b>，而是读 {@link RerankConfigService} 里
 * 已校验通过的不可变快照 {@link RerankConfig}。原因是这个 Bean 一旦刷新失败，
 * {@code @RefreshScope} 代理会在<b>每次解析时</b>重试创建并抛异常，等于把检索打挂；
 * 而快照的语义是"校验不过就整份保留旧值"。字段上的 JSR380 注解由
 * {@link RerankConfigValidator} 用 {@code jakarta.validation.Validator} 显式触发，
 * 刻意<b>不加</b>类级 {@code @Validated}（那会让绑定失败直接抛异常）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@RefreshScope
@ConfigurationProperties(prefix = "kb.rag.rerank-strategy")
public class RerankProperties {

    /** 默认模型重排超时（毫秒） */
    public static final long DEFAULT_MODEL_TIMEOUT_MS = 1500L;

    /** 默认送入重排的候选上限 */
    public static final int DEFAULT_MAX_RERANK_TOP_N = 20;

    /** 默认模型批大小 */
    public static final int DEFAULT_MODEL_BATCH_SIZE = 16;

    /** 总开关：关闭时完全不进入重排逻辑（等价 P3-16） */
    private boolean enabled = false;

    /** 策略（配置码值，解析失败按 NONE 处理） */
    private String strategy = RerankStrategy.NONE.getCode();

    /** 模型重排独立超时（毫秒） */
    @Min(value = 1, message = "必须大于 0 毫秒")
    @Max(value = 600000, message = "不能超过 600000 毫秒（10 分钟）")
    private long modelTimeoutMs = DEFAULT_MODEL_TIMEOUT_MS;

    /** 向量分权重（score_weight 策略） */
    @DecimalMin(value = "0.0", message = "不能为负数")
    @DecimalMax(value = "1.0", message = "不能大于 1.0")
    private double vectorWeight = 0.5D;

    /** BM25 分权重（score_weight 策略） */
    @DecimalMin(value = "0.0", message = "不能为负数")
    @DecimalMax(value = "1.0", message = "不能大于 1.0")
    private double keywordWeight = 0.3D;

    /** RRF 融合分权重（score_weight 策略） */
    @DecimalMin(value = "0.0", message = "不能为负数")
    @DecimalMax(value = "1.0", message = "不能大于 1.0")
    private double rrfWeight = 0.2D;

    /** 重排前后保留的候选上限（防止超大候选集送入模型导致 OOM） */
    @Min(value = 1, message = "至少为 1")
    @Max(value = 500, message = "不能超过 500")
    private int maxRerankTopN = DEFAULT_MAX_RERANK_TOP_N;

    /** 模型重排单批文本对数（批量调用，降低往返次数） */
    @Min(value = 1, message = "至少为 1")
    @Max(value = 128, message = "不能超过 128")
    private int modelBatchSize = DEFAULT_MODEL_BATCH_SIZE;

    /**
     * 本次生效的重排策略。
     *
     * <p>总开关关闭时恒为 {@link RerankStrategy#NONE}；配置值非法同样回落 NONE，
     * 因此调用方只需要判断"是不是 NONE"就能决定要不要进重排分支。</p>
     *
     * @return 生效策略（不为 null）
     */
    public RerankStrategy effectiveStrategy() {
        if (!enabled) {
            return RerankStrategy.NONE;
        }
        return RerankStrategy.fromCode(strategy);
    }

    /**
     * 是否真的需要执行重排（总开关开 + 策略非 NONE）。
     *
     * @return true=需要重排
     */
    public boolean active() {
        return effectiveStrategy() != RerankStrategy.NONE;
    }

    /**
     * 安全的模型重排超时。
     *
     * @return 超时毫秒（非法值回落默认 1500）
     */
    public long safeModelTimeoutMs() {
        return modelTimeoutMs > 0 ? modelTimeoutMs : DEFAULT_MODEL_TIMEOUT_MS;
    }

    /**
     * 安全的候选上限。
     *
     * @return 上限（非法值回落默认 20）
     */
    public int safeMaxRerankTopN() {
        return maxRerankTopN > 0 ? maxRerankTopN : DEFAULT_MAX_RERANK_TOP_N;
    }

    /**
     * 安全的模型批大小。
     *
     * @return 批大小（非法值回落默认 16）
     */
    public int safeModelBatchSize() {
        return modelBatchSize > 0 ? modelBatchSize : DEFAULT_MODEL_BATCH_SIZE;
    }

    /**
     * 安全的向量分权重。
     *
     * @return 权重（负数按 0 处理，避免"配错权重反而把结果排序反转"）
     */
    public double safeVectorWeight() {
        return vectorWeight >= 0D ? vectorWeight : 0D;
    }

    /**
     * 安全的 BM25 分权重。
     *
     * @return 权重（负数按 0 处理）
     */
    public double safeKeywordWeight() {
        return keywordWeight >= 0D ? keywordWeight : 0D;
    }

    /**
     * 安全的 RRF 分权重。
     *
     * @return 权重（负数按 0 处理）
     */
    public double safeRrfWeight() {
        return rrfWeight >= 0D ? rrfWeight : 0D;
    }
}
