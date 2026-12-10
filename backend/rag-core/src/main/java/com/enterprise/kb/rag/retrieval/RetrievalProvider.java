package com.enterprise.kb.rag.retrieval;

/**
 * 【P4-01】检索源抽象（向量 / 关键词，后续可加 ES、图谱等）。
 *
 * <p><b>契约</b>：实现<b>不得抛异常</b>，任何失败都以 {@link ProviderResult#degraded} 形式返回。
 * 理由：编排层要对"某一路挂了但另一路正常"做单源降级，若 provider 抛异常，降级判断会散落到
 * 每个调用点（P3-16 的 {@code retrieveHybrid} 里已经有一层 try/catch，再嵌套就重复了）。</p>
 *
 * @author 企业智能知识库项目组
 */
public interface RetrievalProvider {

    /**
     * 来源标识，用于日志/指标标签（{@code vector} / {@code bm25}）。
     *
     * @return 来源标识
     */
    String source();

    /**
     * 执行召回。
     *
     * @param context 检索上下文（含授权范围）
     * @return 召回结果（永不返回 null）
     */
    ProviderResult retrieve(RetrievalContext context);
}
