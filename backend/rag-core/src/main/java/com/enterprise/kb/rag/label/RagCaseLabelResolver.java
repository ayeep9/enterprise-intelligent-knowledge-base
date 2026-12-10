package com.enterprise.kb.rag.label;

import com.enterprise.kb.rag.dto.RagChunk;

import java.util.ArrayList;
import java.util.List;

/**
 * 【P3-12】失败案例自动标签生成器（<b>纯函数</b>：无 Spring 依赖、无 IO、无随机性）。
 *
 * <p>输入全部来自一次检索结束后已经有的事实（{@link com.enterprise.kb.rag.service.HybridRetriever.RetrievalOutcome}
 * 的 {@code candidateCount/filteredCount} 与最终上下文），因此这里的判定<b>不新增任何检索开销</b>，
 * 也不会因为标签判定而改变检索结果。</p>
 *
 * <p>五条规则的判定口径（与 {@link RagCaseLabel} 的文档一一对应）：</p>
 * <ul>
 *     <li>{@link RagCaseLabel#NO_CHUNK_RETRIEVED}：最终上下文为空 <b>且</b> 向量召回候选数为 0；</li>
 *     <li>{@link RagCaseLabel#RERANK_ALL_FILTERED}：最终上下文为空 <b>且</b> 有召回候选 <b>且</b> 权限剔除数为 0
 *         —— 排除权限因素后仍为空，才归因到阈值/重排；</li>
 *     <li>{@link RagCaseLabel#QUERY_TOO_LONG}：原始查询长度超过落库上限（由调用方传入，避免常量重复）；</li>
 *     <li>{@link RagCaseLabel#KB_PERMISSION_DENY}：权限剔除数 &gt; 0（与最终是否为空无关，
 *         "检索成功但被权限削掉了分片"同样值得观测）；</li>
 *     <li>{@link RagCaseLabel#USER_DISLIKE}：<b>不在此生成</b>，由读取侧按反馈表派生。</li>
 * </ul>
 *
 * <p><b>为什么 {@code NO_CHUNK_RETRIEVED} 要额外要求"最终为空"</b>：缓存命中时 {@code candidateCount} 取的是
 * 首次检索落库的候选数，但仍可能出现"候选数 0 而上下文非空"的边角数据（例如历史缓存字段缺失）；
 * 只按候选数判定会给成功结果打上"无召回"的错误标签。</p>
 *
 * @author 企业智能知识库项目组
 */
public final class RagCaseLabelResolver {

    private RagCaseLabelResolver() {
        // 工具类，禁止实例化
    }

    /**
     * 按五条规则计算标签（返回顺序与 {@link RagCaseLabel} 声明顺序一致，便于落库/展示稳定）。
     *
     * @param query            原始查询文本（<b>未截断</b>，用于判定 {@code query_too_long}）
     * @param candidateCount   向量召回候选数（重排前）
     * @param filteredCount    权限兜底剔除的分片数（不含相似度阈值过滤）
     * @param contexts         最终返回的上下文分片（可空）
     * @param queryLengthLimit 落库查询长度上限（{@code RagQueryHistoryService.QUERY_MAX}）
     * @return 命中的标签（可能为空列表，绝不为 {@code null}）
     */
    public static List<RagCaseLabel> resolve(String query, int candidateCount, int filteredCount,
                                             List<RagChunk> contexts, int queryLengthLimit) {
        List<RagCaseLabel> labels = new ArrayList<>(2);
        boolean emptyResult = contexts == null || contexts.isEmpty();
        boolean candidatesKnown = candidateCount >= 0;
        boolean filteredKnown = filteredCount >= 0;

        if (emptyResult && candidatesKnown && candidateCount == 0) {
            labels.add(RagCaseLabel.NO_CHUNK_RETRIEVED);
        }
        if (emptyResult && candidatesKnown && candidateCount > 0
                && filteredKnown && filteredCount == 0) {
            labels.add(RagCaseLabel.RERANK_ALL_FILTERED);
        }
        if (query != null && queryLengthLimit > 0 && query.length() > queryLengthLimit) {
            labels.add(RagCaseLabel.QUERY_TOO_LONG);
        }
        if (filteredKnown && filteredCount > 0) {
            labels.add(RagCaseLabel.KB_PERMISSION_DENY);
        }
        return labels;
    }
}
