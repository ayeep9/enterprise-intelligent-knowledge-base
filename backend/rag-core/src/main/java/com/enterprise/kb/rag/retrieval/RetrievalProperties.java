package com.enterprise.kb.rag.retrieval;

import com.enterprise.kb.rag.hybrid.RetrievalMode;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.cloud.context.config.annotation.RefreshScope;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 【P4-01】混合检索（向量 + BM25 + 融合 + 重排）的请求级配置。
 *
 * <p><b>与 P3-16 的关系</b>：P3-16 已经交付"向量 + MySQL 全文 BM25 + RRF"的混合召回，
 * 本组配置不重复定义那套参数，而是补齐 P3-16 没覆盖的三件事：</p>
 * <ol>
 *   <li><b>单次请求可覆盖策略</b>（{@code retrievalStrategy} 入参 → {@link RetrievalStrategy}）；</li>
 *   <li><b>重排相似度阈值</b>（{@code rerank.threshold}，低于阈值直接丢弃）；</li>
 *   <li><b>融合算法可选</b>（RRF / 归一化加权求和）。</li>
 * </ol>
 *
 * <p><b>默认全关</b>：{@code enabled=false} 时不会创建任何新的检索编排，
 * 请求路径与基线 {@code ee6f80c} 完全一致（P3-16 的 {@code kb.rag.hybrid.*} 仍按原逻辑生效）。</p>
 *
 * <p><b>非法值一律"回落默认 + WARN"</b>，不抛异常：检索参数配错不应该让应用起不来，
 * 也不应该让某次提问直接 500。同类取舍与 E-08 的 {@code strong} 字段、E-11 的阈值一致。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Getter
@Setter
@RefreshScope
@ConfigurationProperties(prefix = RetrievalProperties.PREFIX)
public class RetrievalProperties {

    /** 配置前缀 */
    public static final String PREFIX = "app.rag.retrieval";

    /** RRF 公式默认 k（业界常用 60） */
    public static final int DEFAULT_RRF_K = 60;

    /** 单路召回默认候选倍数（与 P3-16 同口径：先多召回再融合截断） */
    public static final int DEFAULT_CANDIDATE_MULTIPLIER = 3;

    /** 单路超时默认值（毫秒） */
    public static final long DEFAULT_TIMEOUT_MS = 800L;

    private static final int MIN_TOP_N = 1;
    private static final int MAX_TOP_N = 200;
    private static final int MIN_TOP_K = 1;
    private static final int MAX_TOP_K = 50;
    private static final int MIN_RRF_K = 1;
    private static final int MAX_RRF_K = 1000;
    private static final long MIN_TIMEOUT_MS = 50L;
    private static final long MAX_TIMEOUT_MS = 5000L;
    private static final int MIN_MULTIPLIER = 1;
    private static final int MAX_MULTIPLIER = 10;
    private static final double MAX_WEIGHT = 10.0D;
    private static final int MIN_BM25_QUERY_LENGTH = 1;
    private static final int MAX_BM25_QUERY_LENGTH = 10;

    /** 总开关：false 时完全沿用基线（P3-16 的 `kb.rag.hybrid.*`） */
    private boolean enabled = false;

    /** 配置层默认策略（请求未显式指定时使用；AUTO 表示跟随 `kb.rag.hybrid.mode`） */
    private RetrievalStrategy strategy = RetrievalStrategy.AUTO;

    /** 融合策略 */
    private FusionStrategy fusion = FusionStrategy.RRF;

    /** RRF 公式的 k */
    private int rrfK = DEFAULT_RRF_K;

    /** 单路召回超时（毫秒） */
    private long timeoutMs = DEFAULT_TIMEOUT_MS;

    /** 单路候选倍数：候选数 = topK × 倍数 */
    private int candidateMultiplier = DEFAULT_CANDIDATE_MULTIPLIER;

    /** 低于该长度的 query 跳过 BM25（单字查询在 ngram 全文索引上几乎等于全表扫描） */
    private int bm25MinQueryLength = 2;

    /** 向量路参数 */
    private Vector vector = new Vector();

    /** 关键词路参数 */
    private Bm25 bm25 = new Bm25();

    /** 重排参数 */
    private Rerank rerank = new Rerank();

    /** 【P4-02】检索缓存参数 */
    private Cache cache = new Cache();

    /**
     * 【P4-04】混合检索模式覆盖（{@code null} = 未配置，沿用 {@code kb.rag.hybrid.mode}）。
     *
     * <p>用包装类型而不是枚举默认值，是为了区分"没配"和"配成 VECTOR_ONLY"：
     * 前者必须回落到旧前缀，否则升级后原本打开的混合检索会被本组配置的默认值悄悄关掉。</p>
     */
    private RetrievalMode mode;

    /** 【P4-04】融合后是否按文档去重（{@code null} = 沿用 {@code kb.rag.hybrid.doc-dedup}） */
    private Boolean docDedup;

    /** 【P4-04】BM25 候选倍数覆盖（{@code null} = 沿用 {@code kb.rag.hybrid.bm25-candidate-multiplier}） */
    private Integer bm25CandidateMultiplier;

    /** 【P4-04】BM25 候选上限覆盖（{@code null} = 沿用 {@code kb.rag.hybrid.bm25-max-candidates}） */
    private Integer bm25MaxCandidates;

    /** 【P4-04】默认 topK / minScore 覆盖（空 = 沿用 {@code kb.retrieval.*}） */
    private Defaults defaults = new Defaults();

    /** 已告警过的字段（避免每个请求刷一条 WARN） */
    private final transient Set<String> warned = ConcurrentHashMap.newKeySet();

    /**
     * 向量路参数。
     */
    @Getter
    @Setter
    public static class Vector {

        /** 是否启用向量路 */
        private boolean enabled = true;

        /** 向量路候选条数上限 */
        private int topN = 30;

        /** 融合权重 */
        private double weight = 1.0D;
    }

    /**
     * 关键词（BM25）路参数。
     */
    @Getter
    @Setter
    public static class Bm25 {

        /** 是否启用关键词路 */
        private boolean enabled = true;

        /** 关键词路候选条数上限 */
        private int topN = 30;

        /** 融合权重 */
        private double weight = 0.5D;
    }

    /**
     * 重排参数。
     */
    @Getter
    @Setter
    public static class Rerank {

        /** 是否启用重排 */
        private boolean enabled = true;

        /** 送入重排（并最终返回）的最大条数 */
        private int topK = 10;

        /** 相似度阈值：低于该分的片段直接丢弃（0 表示不过滤） */
        private double threshold = 0.0D;
    }

    /**
     * 【P4-02】检索缓存参数。
     *
     * <p>只放"缓存键口径"相关的开关，缓存本身的 TTL / 前缀仍在
     * {@code kb.cache.retrieval.*}（P3-02 的存量配置组）——两条链路的缓存不是同一个东西，
     * 混在一起会让"关缓存排障"变得猜不透（P4-01 隔离验证时已经踩过三套开关的坑）。</p>
     */
    @Getter
    @Setter
    public static class Cache {

        /**
         * 是否把"检索策略指纹"并入缓存 key。
         *
         * <p>默认 {@code true}：P4-01 之后同一 query 在不同策略下结果不同，
         * 不含指纹必然出现"切策略仍返回旧结果"。置 {@code false} 是<b>灰度回滚通道</b>：
         * key 会逐字回到 P4-01 的旧口径，旧缓存立刻可复用（代价是切策略后可能读到旧结果）。</p>
         */
        private boolean fingerprintEnabled = true;
    }

    /**
     * 【P4-04】检索默认参数覆盖。
     *
     * <p>这两项原本在 {@code kb.retrieval.*}（{@code com.enterprise.kb.vector.config.RetrievalProperties}），
     * 与混合检索分处两个前缀。收敛后新值写这里，旧前缀保留为兼容别名。</p>
     */
    @Getter
    @Setter
    public static class Defaults {

        /** 默认返回条数（{@code null} = 沿用 {@code kb.retrieval.default-top-k}） */
        private Integer topK;

        /** 默认相似度下限（{@code null} = 沿用 {@code kb.retrieval.default-min-score}） */
        private Double minScore;
    }

    /**
     * 缓存指纹开关（null 安全）。
     *
     * @return true 表示指纹参与缓存 key
     */
    public boolean isCacheFingerprintEnabled() {
        return cache == null || cache.isFingerprintEnabled();
    }

    /**
     * 是否真正启用新的编排（总开关 + 至少一路可用）。
     *
     * @return true 表示启用
     */
    public boolean active() {
        return enabled && (isVectorUsable() || isBm25Usable());
    }

    /**
     * 【P4-04】本组配置是否覆盖了任何一项混合检索参数。
     *
     * <p>用于兼容上报：只要用户在 {@code app.rag.retrieval.*} 里配了这些键，
     * 旧前缀 {@code kb.rag.hybrid.*} 就不再是唯一真值，需要提示迁移。</p>
     *
     * @return true 表示存在覆盖
     */
    public boolean hasMixOverride() {
        return mode != null || docDedup != null
                || bm25CandidateMultiplier != null || bm25MaxCandidates != null;
    }

    /**
     * 【P4-04】解析最终生效的检索模式：新配置优先，未配置回落到旧前缀。
     *
     * <p>优先级与 {@code HybridRetrievalProperties#effectiveMode()} 保持一致
     * （模式 &gt; 单路开关；两路都关退回纯向量），差别只是"配置从哪里来"。</p>
     *
     * @param legacyMode 旧前缀算出的模式（{@code kb.rag.hybrid.*}）
     * @return 实际生效模式，永不为 null
     */
    public RetrievalMode resolveEffectiveMode(RetrievalMode legacyMode) {
        if (mode == null) {
            return legacyMode;
        }
        boolean vectorUsable = isVectorUsable();
        boolean bm25Usable = isBm25Usable();
        if (!vectorUsable && !bm25Usable) {
            return RetrievalMode.VECTOR_ONLY;
        }
        return switch (mode) {
            case BM25_ONLY -> bm25Usable ? RetrievalMode.BM25_ONLY : RetrievalMode.VECTOR_ONLY;
            case HYBRID -> {
                if (vectorUsable && bm25Usable) {
                    yield RetrievalMode.HYBRID;
                }
                yield vectorUsable ? RetrievalMode.VECTOR_ONLY : RetrievalMode.BM25_ONLY;
            }
            default -> vectorUsable ? RetrievalMode.VECTOR_ONLY : RetrievalMode.BM25_ONLY;
        };
    }

    /**
     * 【P4-04】解析文档去重开关。
     *
     * @param legacy 旧前缀的值
     * @return 生效值
     */
    public boolean resolveDocDedup(boolean legacy) {
        return docDedup == null ? legacy : docDedup;
    }

    /**
     * 【P4-04】解析 BM25 候选倍数（越界回落旧值）。
     *
     * @param legacy 旧前缀的值
     * @return 生效值
     */
    public int resolveBm25CandidateMultiplier(int legacy) {
        if (bm25CandidateMultiplier == null) {
            return legacy;
        }
        return clampInt("bm25-candidate-multiplier", bm25CandidateMultiplier, MIN_MULTIPLIER,
                MAX_MULTIPLIER, legacy);
    }

    /**
     * 【P4-04】解析 BM25 候选上限（越界回落旧值）。
     *
     * @param legacy 旧前缀的值
     * @return 生效值
     */
    public int resolveBm25MaxCandidates(int legacy) {
        if (bm25MaxCandidates == null) {
            return legacy;
        }
        return clampInt("bm25-max-candidates", bm25MaxCandidates, MIN_TOP_N, MAX_TOP_N, legacy);
    }

    /**
     * 【P4-04】解析默认 topK。
     *
     * @param legacy {@code kb.retrieval.default-top-k}
     * @return 生效值
     */
    public int resolveDefaultTopK(int legacy) {
        if (defaults == null || defaults.getTopK() == null) {
            return legacy;
        }
        return clampInt("defaults.top-k", defaults.getTopK(), MIN_TOP_K, MAX_TOP_K, legacy);
    }

    /**
     * 【P4-04】解析默认 minScore（越界回落旧值）。
     *
     * @param legacy {@code kb.retrieval.default-min-score}
     * @return 生效值
     */
    public double resolveDefaultMinScore(double legacy) {
        if (defaults == null || defaults.getMinScore() == null) {
            return legacy;
        }
        double value = defaults.getMinScore();
        if (Double.isNaN(value) || value < 0.0D || value > 1.0D) {
            warnOnce("defaults.min-score", "defaults.min-score=" + value + " 越界，已回落 " + legacy);
            return legacy;
        }
        return value;
    }

    /**
     * 向量路是否可用（总开关由调用方判断）。
     *
     * @return true 表示可用
     */
    public boolean isVectorUsable() {
        return vector != null && vector.isEnabled();
    }

    /**
     * 关键词路是否可用。
     *
     * @return true 表示可用
     */
    public boolean isBm25Usable() {
        return bm25 != null && bm25.isEnabled();
    }

    /**
     * 重排是否启用。
     *
     * @return true 表示启用
     */
    public boolean rerankActive() {
        return rerank != null && rerank.isEnabled();
    }

    /**
     * 安全的 RRF k。
     *
     * @return k
     */
    public int safeRrfK() {
        return clampInt("rrf-k", rrfK, MIN_RRF_K, MAX_RRF_K, DEFAULT_RRF_K);
    }

    /**
     * 安全的单路超时。
     *
     * @return 毫秒
     */
    public long safeTimeoutMs() {
        long value = timeoutMs;
        if (value < MIN_TIMEOUT_MS || value > MAX_TIMEOUT_MS) {
            warnOnce("timeout-ms", "timeout-ms=" + value + " 越界，已回落 " + DEFAULT_TIMEOUT_MS);
            return DEFAULT_TIMEOUT_MS;
        }
        return value;
    }

    /**
     * 安全的候选倍数。
     *
     * @return 倍数
     */
    public int safeCandidateMultiplier() {
        return clampInt("candidate-multiplier", candidateMultiplier, MIN_MULTIPLIER,
                MAX_MULTIPLIER, DEFAULT_CANDIDATE_MULTIPLIER);
    }

    /**
     * 安全的 BM25 最小查询长度。
     *
     * @return 长度
     */
    public int safeBm25MinQueryLength() {
        return clampInt("bm25-min-query-length", bm25MinQueryLength, MIN_BM25_QUERY_LENGTH,
                MAX_BM25_QUERY_LENGTH, 2);
    }

    /**
     * 向量路候选条数（topK × 倍数，且不超过配置的 topN 上限）。
     *
     * @param topK 期望返回条数
     * @return 候选条数
     */
    public int vectorLimit(int topK) {
        int limit = Math.max(topK, 1) * safeCandidateMultiplier();
        int cap = clampInt("vector.top-n", vector == null ? 30 : vector.getTopN(), MIN_TOP_N,
                MAX_TOP_N, 30);
        return Math.min(limit, cap);
    }

    /**
     * 关键词路候选条数。
     *
     * @param topK 期望返回条数
     * @return 候选条数
     */
    public int bm25Limit(int topK) {
        int limit = Math.max(topK, 1) * safeCandidateMultiplier();
        int cap = clampInt("bm25.top-n", bm25 == null ? 30 : bm25.getTopN(), MIN_TOP_N,
                MAX_TOP_N, 30);
        return Math.min(limit, cap);
    }

    /**
     * 安全的向量权重。
     *
     * @return 权重
     */
    public double safeVectorWeight() {
        return clampWeight("vector.weight", vector == null ? 1.0D : vector.getWeight(), 1.0D);
    }

    /**
     * 安全的 BM25 权重。
     *
     * @return 权重
     */
    public double safeBm25Weight() {
        return clampWeight("bm25.weight", bm25 == null ? 0.5D : bm25.getWeight(), 0.5D);
    }

    /**
     * 安全的返回条数。
     *
     * @param topK 请求期望值
     * @return 实际条数
     */
    public int safeTopK(int topK) {
        int configured = clampInt("rerank.top-k", rerank == null ? 10 : rerank.getTopK(),
                MIN_TOP_K, MAX_TOP_K, 10);
        int requested = clampInt("topK", topK, MIN_TOP_K, MAX_TOP_K, configured);
        return Math.min(requested, configured);
    }

    /**
     * 安全的重排阈值（0 表示不过滤）。
     *
     * @return 阈值
     */
    public double safeThreshold() {
        double value = rerank == null ? 0.0D : rerank.getThreshold();
        if (Double.isNaN(value) || value < 0.0D || value > 1.0D) {
            warnOnce("rerank.threshold", "rerank.threshold=" + value + " 越界（应在 0~1），已回落 0");
            return 0.0D;
        }
        return value;
    }

    /**
     * 融合策略（空安全）。
     *
     * @return 策略
     */
    public FusionStrategy effectiveFusion() {
        return fusion == null ? FusionStrategy.RRF : fusion;
    }

    /**
     * 配置快照（供只读排查使用）。
     *
     * @return 快照
     */
    public Map<String, Object> view() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("enabled", enabled);
        view.put("strategy", strategy == null ? "AUTO" : strategy.name());
        view.put("fusion", effectiveFusion().name());
        view.put("rrfK", safeRrfK());
        view.put("timeoutMs", safeTimeoutMs());
        view.put("candidateMultiplier", safeCandidateMultiplier());
        view.put("bm25MinQueryLength", safeBm25MinQueryLength());
        view.put("vectorEnabled", isVectorUsable());
        view.put("vectorTopN", vector == null ? 30 : vector.getTopN());
        view.put("vectorWeight", safeVectorWeight());
        view.put("bm25Enabled", isBm25Usable());
        view.put("bm25TopN", bm25 == null ? 30 : bm25.getTopN());
        view.put("bm25Weight", safeBm25Weight());
        view.put("rerankEnabled", rerankActive());
        view.put("rerankTopK", rerank == null ? 10 : rerank.getTopK());
        view.put("rerankThreshold", safeThreshold());
        view.put("cacheFingerprintEnabled", isCacheFingerprintEnabled());
        return view;
    }

    /**
     * 区间收敛：越界回落默认值（不是夹到边界），并只告警一次。
     */
    private int clampInt(String field, int value, int min, int max, int fallback) {
        if (value < min || value > max) {
            warnOnce(field, field + "=" + value + " 越界（应在 " + min + "~" + max + "），已回落 " + fallback);
            return fallback;
        }
        return value;
    }

    /**
     * 权重收敛：NaN / 负数 / 超过 10 一律回落默认。
     */
    private double clampWeight(String field, double value, double fallback) {
        if (Double.isNaN(value) || value < 0.0D || value > MAX_WEIGHT) {
            warnOnce(field, field + "=" + value + " 非法（应在 0~" + MAX_WEIGHT + "），已回落 " + fallback);
            return fallback;
        }
        return value;
    }

    /**
     * 每个字段只告警一次，避免按请求刷日志。
     */
    private void warnOnce(String field, String message) {
        if (warned.add(field)) {
            log.warn("【P4-01】混合检索配置非法，已回落默认 | {}", message);
        }
    }
}
