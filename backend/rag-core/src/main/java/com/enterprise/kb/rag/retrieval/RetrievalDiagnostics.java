package com.enterprise.kb.rag.retrieval;

import com.enterprise.kb.common.trace.TraceContext;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 【P4-01】一次检索请求的元信息采集器（响应体里展示"这次检索是怎么来的"）。
 *
 * <p>为什么用 ThreadLocal 而不是改 {@code HybridRetriever.retrieve} 的签名：该方法签名是 P3 系列
 * 的红线（缓存指纹、预热、并行、报表全都在调用），加参数会波及十几处调用点；
 * 而"诊断信息"本质是请求级上下文，生命周期就是一次 HTTP 请求，正好适合 ThreadLocal。</p>
 *
 * <p><b>必须配对</b>：{@link #begin(String, List)} 与 {@link #finishAndClear()} 必须成对出现，
 * 且清理放在 {@code finally}——线程池复用时不清理会把上一个请求的元信息泄漏给下一个请求
 * （P3 系列在 MDC/安全上下文上反复踩过同一个坑）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Component
public class RetrievalDiagnostics {

    private static final ThreadLocal<Snapshot> CURRENT = new ThreadLocal<>();

    /**
     * 开始一次诊断采集（覆盖同线程上一次未清理的快照，避免脏数据）。
     *
     * @param strategyRaw  请求传入的策略（可为空）
     * @param scope        授权范围（可为空）
     */
    public void begin(String strategyRaw, List<Long> scope) {
        Snapshot snapshot = new Snapshot(RetrievalStrategy.parse(strategyRaw));
        snapshot.authorizedScope = scope == null ? List.of() : List.copyOf(scope);
        snapshot.traceId = TraceContext.currentOrNull();
        CURRENT.set(snapshot);
    }

    /**
     * 当前快照（可能为 null，表示不在被采集的请求里）。
     *
     * @return 快照
     */
    public Snapshot peek() {
        return CURRENT.get();
    }

    /**
     * 记录某一路的召回条数。
     *
     * @param source 来源
     * @param count  条数
     */
    public void sourceCount(String source, int count) {
        Snapshot snapshot = CURRENT.get();
        if (snapshot != null) {
            snapshot.sourceCounts.put(source, count);
        }
    }

    /**
     * 记录本次使用的融合策略。
     *
     * @param fusion 策略
     */
    public void fusion(FusionStrategy fusion) {
        Snapshot snapshot = CURRENT.get();
        if (snapshot != null) {
            snapshot.fusion = fusion;
        }
    }

    /**
     * 记录重排阈值与实际最高分。
     *
     * @param threshold 阈值
     * @param peak      最高分
     */
    public void score(double threshold, double peak) {
        Snapshot snapshot = CURRENT.get();
        if (snapshot != null) {
            snapshot.threshold = threshold;
            snapshot.peakScore = peak;
        }
    }

    /**
     * 记录降级。
     *
     * @param reason 降级原因
     */
    public void degrade(String reason) {
        Snapshot snapshot = CURRENT.get();
        if (snapshot != null) {
            snapshot.degraded = true;
            snapshot.degradedReason = reason == null ? "" : reason;
        }
    }

    /**
     * 记录最终返回条数。
     *
     * @param count 条数
     */
    public void contextCount(int count) {
        Snapshot snapshot = CURRENT.get();
        if (snapshot != null) {
            snapshot.contextCount = count;
        }
    }

    /**
     * 结束采集并清理 ThreadLocal。
     *
     * @return 快照（无采集时返回 null）
     */
    public Snapshot finishAndClear() {
        Snapshot snapshot = CURRENT.get();
        CURRENT.remove();
        return snapshot;
    }

    /**
     * 只清理不返回（异常路径用）。
     */
    public void clear() {
        CURRENT.remove();
    }

    /**
     * 请求级诊断快照。
     */
    public static class Snapshot {

        /** 请求策略 */
        private final RetrievalStrategy strategy;

        /** 授权范围 */
        private List<Long> authorizedScope = List.of();

        /** 链路 ID */
        private String traceId;

        /** 各源召回条数 */
        private final Map<String, Integer> sourceCounts = new LinkedHashMap<>();

        /** 融合策略 */
        private FusionStrategy fusion;

        /** 重排阈值 */
        private double threshold;

        /** 融合后最高分 */
        private double peakScore;

        /** 最终返回条数 */
        private int contextCount;

        /** 是否降级 */
        private boolean degraded;

        /** 降级原因 */
        private String degradedReason = "";

        /**
         * 构造。
         *
         * @param strategy 策略
         */
        public Snapshot(RetrievalStrategy strategy) {
            this.strategy = strategy;
        }

        public RetrievalStrategy strategy() {
            return strategy;
        }

        public List<Long> authorizedScope() {
            return authorizedScope;
        }

        public String traceId() {
            return traceId;
        }

        public Map<String, Integer> sourceCounts() {
            return sourceCounts;
        }

        public FusionStrategy fusion() {
            return fusion;
        }

        public double threshold() {
            return threshold;
        }

        public double peakScore() {
            return peakScore;
        }

        public int contextCount() {
            return contextCount;
        }

        public String degradedReason() {
            return degradedReason;
        }

        public boolean degraded() {
            return degraded;
        }

        /**
         * 响应体视图（对外字段名固定，便于前端/报表直接消费）。
         *
         * @return 视图
         */
        public Map<String, Object> toView() {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("strategy", strategy.name());
            view.put("sources", new LinkedHashMap<>(sourceCounts));
            view.put("fusion", fusion == null ? null : fusion.name());
            view.put("threshold", round(threshold));
            view.put("peakScore", round(peakScore));
            view.put("contextCount", contextCount);
            view.put("degraded", degraded);
            view.put("degradedReason", degradedReason);
            return view;
        }

        private double round(double value) {
            return Math.round(value * 10000.0D) / 10000.0D;
        }
    }
}
