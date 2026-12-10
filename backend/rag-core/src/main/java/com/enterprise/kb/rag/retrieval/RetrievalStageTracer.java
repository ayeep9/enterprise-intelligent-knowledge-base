package com.enterprise.kb.rag.retrieval;

import com.enterprise.kb.common.tracing.ManualSpan;
import org.springframework.stereotype.Component;

import java.util.function.Supplier;

/**
 * 【P4-01】检索阶段 Span 埋点：把一次混合检索拆成四段，在 Zipkin 里形成完整瀑布。
 *
 * <p><b>为什么单独一个 Bean</b>：{@code @ManualSpan} 由 {@code TracingSpanAspect} 通过 Spring AOP
 * 织入，<b>类内自调用不会走代理</b>——如果这四个方法写在编排类里互相调用，Span 一个都不会出现
 * （这是 Spring AOP 最经典的坑，P3 系列在 {@code RrfFusion} 上也踩过同类问题）。
 * 因此这里必须是独立 Bean，由编排层从外部调用。</p>
 *
 * <p>追踪总开关关闭时（{@code app.base.tracing.enabled=false}），切面直接放行，
 * 这里只是多一层方法调用，<b>没有</b>额外对象分配或异常风险。</p>
 *
 * @author 企业智能知识库项目组
 */
@Component
public class RetrievalStageTracer {

    /** 阶段名：向量召回 */
    public static final String STAGE_VECTOR = "retrieval.vector";

    /** 阶段名：关键词召回 */
    public static final String STAGE_BM25 = "retrieval.bm25";

    /** 阶段名：融合 */
    public static final String STAGE_FUSE = "retrieval.fuse";

    /** 阶段名：重排 */
    public static final String STAGE_RERANK = "retrieval.rerank";

    /**
     * 记录向量召回阶段的 Span。
     *
     * @param supplier 实际召回逻辑
     * @param <T>      返回值类型
     * @return 召回结果
     */
    @ManualSpan(name = STAGE_VECTOR, tags = {"stage=vector"})
    public <T> T vector(Supplier<T> supplier) {
        return supplier.get();
    }

    /**
     * 记录关键词召回阶段的 Span。
     *
     * @param supplier 实际召回逻辑
     * @param <T>      返回值类型
     * @return 召回结果
     */
    @ManualSpan(name = STAGE_BM25, tags = {"stage=bm25"})
    public <T> T bm25(Supplier<T> supplier) {
        return supplier.get();
    }

    /**
     * 记录融合阶段的 Span。
     *
     * @param supplier 实际融合逻辑
     * @param <T>      返回值类型
     * @return 融合结果
     */
    @ManualSpan(name = STAGE_FUSE, tags = {"stage=fuse"})
    public <T> T fuse(Supplier<T> supplier) {
        return supplier.get();
    }

    /**
     * 记录重排阶段的 Span。
     *
     * @param supplier 实际重排逻辑
     * @param <T>      返回值类型
     * @return 重排结果
     */
    @ManualSpan(name = STAGE_RERANK, tags = {"stage=rerank"})
    public <T> T rerank(Supplier<T> supplier) {
        return supplier.get();
    }
}
