package com.enterprise.kb.rag.hybrid;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.cloud.context.config.annotation.RefreshScope;
import org.springframework.stereotype.Component;

/**
 * 【P3-16】混合检索配置，对应 {@code kb.rag.hybrid.*}。
 *
 * <p><b>【P4-04】已进入兼容期，新配置请写 {@code app.rag.retrieval.*}</b>：
 * 模式、文档去重、BM25 候选倍数/上限四项已在新前缀提供同名覆盖项，
 * 新值非空时优先于本类；本类保留只为让存量 yaml 与 Nacos 配置继续生效。
 * 过渡期结束后（见 README 迁移计划）可移除本前缀。</p>
 *
 * <p><b>为什么单独一个配置类</b>：{@code RagProperties} 是 P3-01 起就在用的存量配置，
 * 往里加字段会改变它在配置绑定失败时的整体行为（一个字段写错，整个 {@code kb.rag}
 * 节点绑定失败）。混合检索是可选能力，独立前缀可以做到"配置写错只影响混合检索，
 * 纯向量链路照常工作"。</p>
 *
 * <p><b>默认值与向下兼容</b>：{@link #enabled} 默认 {@code false}，此时
 * {@link #effectiveMode()} 恒为 {@link RetrievalMode#VECTOR_ONLY}，与 P3-16 之前完全一致。
 * 即使把 {@code enabled} 打开，只要两路开关都保持默认，仍然是纯向量。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@RefreshScope
@Deprecated(since = "P4-04", forRemoval = false)
@ConfigurationProperties(prefix = "kb.rag.hybrid")
public class HybridRetrievalProperties {

    /** 混合检索总开关；关闭时无条件走纯向量（默认关闭，保证升级零行为变化） */
    private boolean enabled = false;

    /** 期望的检索模式；实际生效模式还要受两路开关约束，见 {@link #effectiveMode()} */
    private RetrievalMode mode = RetrievalMode.VECTOR_ONLY;

    /** 向量检索开关（Milvus 一路） */
    private boolean vectorEnabled = true;

    /** BM25 关键词检索开关（MySQL 全文索引一路） */
    private boolean bm25Enabled = true;

    /** 向量一路在 RRF 融合中的权重，必须大于 0 */
    private double vectorWeight = 1.0D;

    /** BM25 一路在 RRF 融合中的权重，必须大于 0 */
    private double bm25Weight = 1.0D;

    /**
     * RRF 平滑常数 k。
     *
     * <p>RRF 打分为 {@code Σ weight / (k + rank)}，k 越大越"压平"头部差距。
     * 取业界常用的 60：既能让 rank1 相对 rank2 有明显优势，又不至于让第 2 名之后
     * 全部塌成同一个分数。</p>
     */
    private int rrfK = 60;

    /**
     * 并行召回的等待超时（毫秒）。任一一路超时即降级为另一路结果。
     *
     * <p>默认 800ms：BM25 走本地 MySQL（通常 &lt;50ms），向量检索是主要耗时方，
     * 800ms 足以覆盖 P95，又能避免向量库抖动时把整个请求拖到分钟级。</p>
     */
    private long timeoutMs = 800L;

    /** BM25 参与召回的最小查询长度，过短的查询（如单个字符）全文索引区分度极低 */
    private int bm25MinQueryLength = 2;

    /** BM25 一路的候选倍数，最终候选数 = min(候选倍数 × topK, 候选上限) */
    private int bm25CandidateMultiplier = 3;

    /** BM25 一路的候选数上限 */
    private int bm25MaxCandidates = 60;

    /**
     * 融合后是否按文档去重（同一文档只保留融合分最高的一条）。
     *
     * <p>默认开启，对应任务书"相同文档只保留最高分记录"。关掉它的场景是：某个文档被切成
     * 很多强相关切片，去重后会把"同一份资料的不同段落"压成一条，反而损失上下文——
     * 这时把开关置 false 即可回到"按切片保留"。</p>
     */
    private boolean docDedup = true;

    /**
     * 计算实际生效的检索模式。
     *
     * <p>优先级：总开关 &gt; 模式 &gt; 单路开关。任何一路被关掉时，
     * 混合模式会退化成剩下的那一路；两路都关时退回纯向量（而不是"什么都不查"），
     * 因为返回空结果对使用者来说与"检索坏了"无法区分。</p>
     *
     * @return 实际生效模式，永不返回 {@code null}
     */
    public RetrievalMode effectiveMode() {
        if (!enabled) {
            return RetrievalMode.VECTOR_ONLY;
        }
        boolean vectorUsable = vectorEnabled;
        boolean bm25Usable = bm25Enabled;
        if (!vectorUsable && !bm25Usable) {
            return RetrievalMode.VECTOR_ONLY;
        }
        RetrievalMode desired = mode == null ? RetrievalMode.VECTOR_ONLY : mode;
        return switch (desired) {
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
     * 是否真正需要两路并行（即生效模式为混合且两路都可用）。
     *
     * @return {@code true} 表示需要并行召回 + RRF 融合
     */
    public boolean parallelHybrid() {
        return effectiveMode() == RetrievalMode.HYBRID;
    }

    /**
     * 向量权重的安全取值：非正数按 1.0 处理，避免 RRF 打分全为 0 导致排序退化。
     *
     * @return 大于 0 的权重
     */
    public double safeVectorWeight() {
        return vectorWeight > 0 ? vectorWeight : 1.0D;
    }

    /**
     * BM25 权重的安全取值：非正数按 1.0 处理。
     *
     * @return 大于 0 的权重
     */
    public double safeBm25Weight() {
        return bm25Weight > 0 ? bm25Weight : 1.0D;
    }

    /**
     * RRF 常数 k 的安全取值：小于 1 时按 1 处理（k=0 会让 rank 与分母相同，语义失真）。
     *
     * @return 至少为 1 的 k
     */
    public int safeRrfK() {
        return rrfK >= 1 ? rrfK : 1;
    }

    /**
     * 并行超时的安全取值：非正数按 800ms 处理。
     *
     * @return 大于 0 的超时毫秒数
     */
    public long safeTimeoutMs() {
        return timeoutMs > 0 ? timeoutMs : 800L;
    }
}
