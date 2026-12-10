package com.enterprise.kb.rag.rerank.strategy;

/**
 * 【P3-18】重排配置的<b>不可变快照</b>（热刷新后的"当前生效配置"）。
 *
 * <p><b>为什么要有快照，而不是直接读 {@link RerankProperties}</b>：
 * {@code RerankProperties} 是可变 Bean，Nacos 推送时 Spring 会重新绑定它；
 * 如果检索线程在"字段改到一半"的时刻读到它，可能拿到"新 enabled + 旧权重"这种
 * 半新半旧的组合。快照是"一次性替换的整份配置"，读侧永远看到某一版的完整状态。</p>
 *
 * <p>快照还承担<b>非法配置兜底</b>的载体：校验失败的推送不会生成新快照，
 * 上一次成功加载的快照继续服务，因此"配置写错"永远不会把检索打挂。</p>
 *
 * @param enabled         总开关
 * @param strategy        策略配置码值（未解析的原始字符串，便于回显与排障）
 * @param modelTimeoutMs  模型重排超时（毫秒）
 * @param vectorWeight    向量分权重
 * @param keywordWeight   BM25 分权重
 * @param rrfWeight       RRF 融合分权重
 * @param maxRerankTopN   送入重排的候选上限
 * @param modelBatchSize  模型重排批大小
 * @param loadedAt        本快照生效时间（毫秒时间戳，排障与看板用）
 * @author 企业智能知识库项目组
 */
public record RerankConfig(boolean enabled, String strategy, long modelTimeoutMs, double vectorWeight,
                           double keywordWeight, double rrfWeight, int maxRerankTopN, int modelBatchSize,
                           long loadedAt) {

    /**
     * 由配置 Bean 生成快照（启动首次加载 / 单测回退路径）。
     *
     * @param properties 配置 Bean（可为 null）
     * @return 快照（永不为 null）
     */
    public static RerankConfig from(RerankProperties properties) {
        if (properties == null) {
            return defaults();
        }
        return new RerankConfig(properties.isEnabled(), properties.getStrategy(),
                properties.getModelTimeoutMs(), properties.getVectorWeight(),
                properties.getKeywordWeight(), properties.getRrfWeight(),
                properties.getMaxRerankTopN(), properties.getModelBatchSize(),
                System.currentTimeMillis());
    }

    /**
     * 出厂默认快照（与 {@link RerankProperties} 的字段默认值一致：关闭重排）。
     *
     * @return 默认快照
     */
    public static RerankConfig defaults() {
        RerankProperties properties = new RerankProperties();
        return from(properties);
    }

    /**
     * 本次生效的重排策略。
     *
     * <p>与 {@link RerankProperties#effectiveStrategy()} 语义完全一致：
     * 总开关关闭恒为 {@link RerankStrategy#NONE}；策略码值解析失败同样回落 NONE。</p>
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
     * 是否需要执行重排。
     *
     * @return true=需要重排
     */
    public boolean active() {
        return effectiveStrategy() != RerankStrategy.NONE;
    }

    /**
     * 安全的模型重排超时。
     *
     * @return 超时毫秒（非正数回落默认 1500）
     */
    public long safeModelTimeoutMs() {
        return modelTimeoutMs > 0 ? modelTimeoutMs : RerankProperties.DEFAULT_MODEL_TIMEOUT_MS;
    }

    /**
     * 安全的候选上限。
     *
     * @return 上限（非正数回落默认 20）
     */
    public int safeMaxRerankTopN() {
        return maxRerankTopN > 0 ? maxRerankTopN : RerankProperties.DEFAULT_MAX_RERANK_TOP_N;
    }

    /**
     * 安全的模型批大小。
     *
     * @return 批大小（非正数回落默认 16）
     */
    public int safeModelBatchSize() {
        return modelBatchSize > 0 ? modelBatchSize : RerankProperties.DEFAULT_MODEL_BATCH_SIZE;
    }

    /**
     * 安全的向量分权重。
     *
     * @return 权重（负数按 0）
     */
    public double safeVectorWeight() {
        return vectorWeight >= 0D ? vectorWeight : 0D;
    }

    /**
     * 安全的 BM25 分权重。
     *
     * @return 权重（负数按 0）
     */
    public double safeKeywordWeight() {
        return keywordWeight >= 0D ? keywordWeight : 0D;
    }

    /**
     * 安全的 RRF 分权重。
     *
     * @return 权重（负数按 0）
     */
    public double safeRrfWeight() {
        return rrfWeight >= 0D ? rrfWeight : 0D;
    }

    /**
     * 三路权重之和（校验与日志用）。
     *
     * @return 权重和
     */
    public double weightSum() {
        return vectorWeight + keywordWeight + rrfWeight;
    }

    /**
     * 单行配置摘要（日志与 Actuator 回显用，不含任何凭据）。
     *
     * @return 摘要文本
     */
    public String summary() {
        return "enabled=" + enabled + ", strategy=" + strategy + ", effective=" + effectiveStrategy().getCode()
                + ", modelTimeoutMs=" + modelTimeoutMs + ", weights=" + vectorWeight + "/" + keywordWeight
                + "/" + rrfWeight + ", maxRerankTopN=" + maxRerankTopN + ", modelBatchSize=" + modelBatchSize;
    }
}
