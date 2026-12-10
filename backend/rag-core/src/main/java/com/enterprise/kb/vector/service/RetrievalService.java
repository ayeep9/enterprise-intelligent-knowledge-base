package com.enterprise.kb.vector.service;

import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.document.entity.KbChunk;
import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.mapper.KbChunkMapper;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.knowledgebase.entity.KnowledgeBase;
import com.enterprise.kb.knowledgebase.mapper.KnowledgeBaseMapper;
import com.enterprise.kb.knowledgebase.service.KbMembershipService;
import com.enterprise.kb.vector.config.RetrievalProperties;
import com.enterprise.kb.vector.dto.SearchHit;
import com.enterprise.kb.vector.dto.SearchRequest;
import com.enterprise.kb.vector.dto.SearchResponse;
import com.enterprise.kb.vector.embedding.EmbeddingClient;
import com.enterprise.kb.vector.store.VectorMatch;
import com.enterprise.kb.vector.store.VectorStore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 向量检索服务（RAG 的召回环节）。
 *
 * <p><b>权限隔离的关键在这里</b>：把"当前用户可见的知识库ID集合"作为过滤条件
 * 下推到 Milvus，而不是先全量召回再在应用层剔除。原因：</p>
 * <ul>
 *     <li>若不过滤，topK 名额会被无权数据占满，用户可能一条都搜不到；</li>
 *     <li>应用层过滤一旦漏写，就是数据越权——把边界放在数据库查询里更可靠。</li>
 * </ul>
 *
 * <p><b>请求参数只能收窄范围</b>：调用方传入的 {@code kbIds} 会与可见集合求交集，
 * 传了无权访问的ID不会越权，只是被忽略。</p>
 *
 * <p><b>正文回表 MySQL 取</b>：向量库只存 ID 与向量。因此向量库里残留的陈旧向量
 * （对应已删除的切片）会因为回表查不到而被自然丢弃，
 * 最坏结果是"少几条命中"而不是"返回已被删除的内容"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RetrievalService {

    private final EmbeddingClient embeddingClient;
    private final VectorStore vectorStore;
    private final KbChunkMapper chunkMapper;
    private final KbDocumentMapper documentMapper;
    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final KbMembershipService kbMembershipService;
    private final RetrievalProperties retrievalProperties;

    /** 【P4-04】新前缀（app.rag.retrieval.defaults.*）覆盖；为 null 时沿用 kb.retrieval.* */
    @Autowired(required = false)
    private com.enterprise.kb.rag.retrieval.RetrievalProperties mixRetrievalProperties;

    /**
     * 执行相似度检索。
     *
     * @param request 检索请求
     * @return 检索结果
     */
    public SearchResponse search(SearchRequest request) {
        long startAt = System.currentTimeMillis();
        Long userId = SecurityUtils.getCurrentUserId();

        List<Long> accessibleKbIds = kbMembershipService.listAccessibleKbIds(userId);
        List<Long> scope = resolveScope(request.getKbIds(), accessibleKbIds);
        int topK = request.getTopK() == null ? resolveDefaultTopK() : request.getTopK();
        double minScore = request.getMinScore() == null
                ? resolveDefaultMinScore() : request.getMinScore();

        if (scope.isEmpty()) {
            log.info("检索范围为空，直接返回空结果 | userId={} | 可见知识库={} | 请求限定={}",
                    userId, accessibleKbIds, request.getKbIds());
            return buildResponse(request.getQuery(), scope, topK, List.of(), startAt);
        }

        float[] queryVector = embeddingClient.embed(request.getQuery());
        List<VectorMatch> matches = vectorStore.search(queryVector, scope, topK, minScore);
        List<SearchHit> hits = toHits(matches);

        long elapsed = System.currentTimeMillis() - startAt;
        log.info("向量检索完成 | userId={} | 检索范围={} | 候选={} | 命中={} | provider={} | 耗时={}ms",
                userId, scope, matches.size(), hits.size(), embeddingClient.providerName(), elapsed);
        return buildResponse(request.getQuery(), scope, topK, hits, startAt);
    }

    /**
     * 计算实际检索范围：请求参数与可见集合求交集（只收窄，不放大）。
     *
     * @param requested  请求限定的知识库ID，可为空
     * @param accessible 用户可见的知识库ID
     * @return 实际检索范围
     */
    private List<Long> resolveScope(List<Long> requested, List<Long> accessible) {
        if (accessible == null || accessible.isEmpty()) {
            return List.of();
        }
        if (requested == null || requested.isEmpty()) {
            return accessible;
        }
        Set<Long> accessibleSet = new HashSet<>(accessible);
        List<Long> scope = requested.stream()
                .filter(Objects::nonNull)
                .distinct()
                .filter(accessibleSet::contains)
                .toList();
        if (scope.size() < requested.stream().filter(Objects::nonNull).distinct().count()) {
            log.warn("检索请求中部分知识库不在用户可见范围内，已忽略 | requested={} | 实际范围={}",
                    requested, scope);
        }
        return scope;
    }

    /**
     * 把向量命中项转换为带正文的检索结果。
     *
     * @param matches 向量命中项
     * @return 检索结果
     */
    private List<SearchHit> toHits(List<VectorMatch> matches) {
        if (matches == null || matches.isEmpty()) {
            return List.of();
        }
        List<Long> chunkIds = matches.stream().map(VectorMatch::chunkId).distinct().toList();
        Map<Long, KbChunk> chunkMap = chunkMapper.selectBatchIds(chunkIds).stream()
                .collect(Collectors.toMap(KbChunk::getId, Function.identity()));
        if (chunkMap.isEmpty()) {
            log.warn("检索命中的切片在数据库中均不存在，可能存在大量陈旧向量 | 命中数={}", matches.size());
            return List.of();
        }

        Set<Long> docIds = chunkMap.values().stream().map(KbChunk::getDocId).collect(Collectors.toSet());
        Map<Long, String> docNameMap = documentMapper.selectBatchIds(docIds).stream()
                .collect(Collectors.toMap(KbDocument::getId, KbDocument::getFileName, (a, b) -> a));

        Set<Long> kbIds = chunkMap.values().stream().map(KbChunk::getKbId).collect(Collectors.toSet());
        Map<Long, String> kbNameMap = knowledgeBaseMapper.selectBatchIds(kbIds).stream()
                .collect(Collectors.toMap(KnowledgeBase::getId, KnowledgeBase::getName, (a, b) -> a));

        List<SearchHit> hits = new ArrayList<>(matches.size());
        for (VectorMatch match : matches) {
            KbChunk chunk = chunkMap.get(match.chunkId());
            if (chunk == null) {
                // 陈旧向量：向量库里有、MySQL 里已删。丢弃即可，不影响其余结果
                log.debug("丢弃陈旧向量命中 | chunkId={}", match.chunkId());
                continue;
            }
            hits.add(SearchHit.builder()
                    .chunkId(chunk.getId())
                    .chunkIndex(chunk.getChunkIndex())
                    .score(match.score())
                    .content(chunk.getContent())
                    .charStart(chunk.getCharStart())
                    .charEnd(chunk.getCharEnd())
                    .docId(chunk.getDocId())
                    .docName(docNameMap.get(chunk.getDocId()))
                    .kbId(chunk.getKbId())
                    .kbName(kbNameMap.get(chunk.getKbId()))
                    .build());
        }
        return hits;
    }

    /**
     * 构建响应。
     *
     * @param query   查询文本
     * @param scope   实际检索范围
     * @param topK    返回条数
     * @param hits    命中项
     * @param startAt 开始时间戳
     * @return 响应
     */
    private SearchResponse buildResponse(String query, List<Long> scope, int topK,
                                         List<SearchHit> hits, long startAt) {
        return SearchResponse.builder()
                .query(query)
                .provider(embeddingClient.providerName())
                .dimension(embeddingClient.dimension())
                .searchedKbIds(scope)
                .topK(topK)
                .hitCount(hits.size())
                .elapsedMs(System.currentTimeMillis() - startAt)
                .hits(hits)
                .build();
    }

    /**
     * 【P4-04】解析默认 topK：新前缀优先，未配置时回落 {@code kb.retrieval.default-top-k}。
     *
     * @return 生效值
     */
    private int resolveDefaultTopK() {
        int legacy = retrievalProperties.getDefaultTopK();
        return mixRetrievalProperties == null ? legacy : mixRetrievalProperties.resolveDefaultTopK(legacy);
    }

    /**
     * 【P4-04】解析默认 minScore：新前缀优先，未配置时回落 {@code kb.retrieval.default-min-score}。
     *
     * @return 生效值
     */
    private double resolveDefaultMinScore() {
        double legacy = retrievalProperties.getDefaultMinScore();
        return mixRetrievalProperties == null ? legacy : mixRetrievalProperties.resolveDefaultMinScore(legacy);
    }
}
