package com.enterprise.kb.vector.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.document.entity.KbChunk;
import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.mapper.KbChunkMapper;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.knowledgebase.mapper.KnowledgeBaseMapper;
import com.enterprise.kb.knowledgebase.service.KbMembershipService;
import com.enterprise.kb.vector.config.EmbeddingProperties;
import com.enterprise.kb.vector.config.MilvusProperties;
import com.enterprise.kb.vector.dto.VectorStatsResponse;
import com.enterprise.kb.vector.dto.VectorizeResponse;
import com.enterprise.kb.vector.embedding.EmbeddingClient;
import com.enterprise.kb.vector.store.VectorStore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 向量化编排服务（对外入口）。
 *
 * <p>职责：权限校验 → 统计待处理切片 → 提交异步任务；以及向量化状态总览。</p>
 *
 * <p>与解析一样采用<b>异步 + 状态可观测</b>的模式：接口立即返回，
 * 进度通过切片自身的 {@code vector_status} 汇总展示。
 * 这样既不会被长耗时的批量向量化拖垮 HTTP 请求，也不需要额外设计一套任务表。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VectorizationService {

    /** 知识库批量向量化的单次上限，避免一次任务过大 */
    private static final int DEFAULT_KB_BATCH_LIMIT = 500;

    private final KbChunkMapper chunkMapper;
    private final KbDocumentMapper documentMapper;
    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final KbMembershipService kbMembershipService;
    private final EmbeddingClient embeddingClient;
    private final VectorStore vectorStore;
    private final VectorizationWorker vectorizationWorker;
    private final EmbeddingProperties embeddingProperties;
    private final MilvusProperties milvusProperties;

    /**
     * 触发某个文档的向量化（异步）。
     *
     * @param documentId 文档ID
     * @return 触发结果
     */
    public VectorizeResponse triggerDocumentVectorization(Long documentId) {
        Long userId = SecurityUtils.getCurrentUserId();
        KbDocument document = documentMapper.selectById(documentId);
        if (document == null) {
            throw new BusinessException(ResultCode.DOCUMENT_NOT_FOUND);
        }
        if (!kbMembershipService.canWrite(userId, document.getKbId())) {
            log.warn("触发向量化被拒：无知识库写权限 | userId={} | kbId={}", userId, document.getKbId());
            throw new BusinessException(ResultCode.KB_ACCESS_DENIED);
        }

        long pending = countChunks(Wrappers.<KbChunk>lambdaQuery()
                .eq(KbChunk::getDocId, documentId)
                .ne(KbChunk::getVectorStatus, KbChunk.VECTOR_STATUS_DONE));
        long done = countChunks(Wrappers.<KbChunk>lambdaQuery()
                .eq(KbChunk::getDocId, documentId)
                .eq(KbChunk::getVectorStatus, KbChunk.VECTOR_STATUS_DONE));

        if (pending == 0) {
            return buildResponse("document:" + documentId, 0, (int) done,
                    "没有待向量化的切片（可能尚未解析，或切片均已向量化）");
        }

        vectorizationWorker.vectorizeDocumentAsync(documentId);
        log.info("向量化任务已提交 | documentId={} | 待处理切片={} | operatorId={}",
                documentId, pending, userId);
        return buildResponse("document:" + documentId, (int) pending, (int) done,
                "已提交向量化任务，可通过状态接口观察进度");
    }

    /**
     * 触发某个知识库的批量向量化（异步），用于补齐历史数据或重试失败切片。
     *
     * @param kbId  知识库ID
     * @param limit 单次处理上限，为空取默认值
     * @return 触发结果
     */
    public VectorizeResponse triggerKnowledgeBaseVectorization(Long kbId, Integer limit) {
        Long userId = SecurityUtils.getCurrentUserId();
        if (knowledgeBaseMapper.selectById(kbId) == null) {
            throw new BusinessException(ResultCode.KB_NOT_FOUND);
        }
        if (!kbMembershipService.canWrite(userId, kbId)) {
            log.warn("触发知识库向量化被拒：无写权限 | userId={} | kbId={}", userId, kbId);
            throw new BusinessException(ResultCode.KB_ACCESS_DENIED);
        }

        int batchLimit = (limit == null || limit <= 0) ? DEFAULT_KB_BATCH_LIMIT : limit;
        long pending = countChunks(Wrappers.<KbChunk>lambdaQuery()
                .eq(KbChunk::getKbId, kbId)
                .ne(KbChunk::getVectorStatus, KbChunk.VECTOR_STATUS_DONE));

        if (pending == 0) {
            return buildResponse("knowledge-base:" + kbId, 0, 0, "该知识库没有待向量化的切片");
        }

        vectorizationWorker.vectorizeKnowledgeBaseAsync(kbId, batchLimit);
        log.info("知识库向量化任务已提交 | kbId={} | 待处理切片={} | 单次上限={} | operatorId={}",
                kbId, pending, batchLimit, userId);
        return buildResponse("knowledge-base:" + kbId, (int) Math.min(pending, batchLimit), 0,
                "已提交向量化任务（单次最多处理 " + batchLimit + " 个切片）");
    }

    /**
     * 向量化状态总览。
     *
     * @return 状态
     */
    public VectorStatsResponse stats() {
        return VectorStatsResponse.builder()
                .provider(embeddingClient.providerName())
                .dimension(embeddingClient.dimension())
                .collection(milvusProperties.getCollectionName())
                .vectorCount(vectorStore.count())
                .pendingChunks(countChunks(Wrappers.<KbChunk>lambdaQuery()
                        .eq(KbChunk::getVectorStatus, KbChunk.VECTOR_STATUS_PENDING)))
                .vectorizedChunks(countChunks(Wrappers.<KbChunk>lambdaQuery()
                        .eq(KbChunk::getVectorStatus, KbChunk.VECTOR_STATUS_DONE)))
                .failedChunks(countChunks(Wrappers.<KbChunk>lambdaQuery()
                        .eq(KbChunk::getVectorStatus, KbChunk.VECTOR_STATUS_FAILED)))
                .totalChunks(countChunks(Wrappers.<KbChunk>lambdaQuery()))
                .build();
    }

    /**
     * 统计切片数量。
     *
     * @param wrapper 查询条件
     * @return 数量
     */
    private long countChunks(LambdaQueryWrapper<KbChunk> wrapper) {
        Long count = chunkMapper.selectCount(wrapper);
        return count == null ? 0L : count;
    }

    /**
     * 构建响应。
     *
     * @param scope    作用范围
     * @param accepted 本次接受处理的数量
     * @param skipped  跳过的数量（已向量化）
     * @param message  提示信息
     * @return 响应
     */
    private VectorizeResponse buildResponse(String scope, int accepted, int skipped, String message) {
        return VectorizeResponse.builder()
                .scope(scope)
                .accepted(accepted)
                .skipped(skipped)
                .provider(embeddingClient.providerName())
                .dimension(embeddingClient.dimension())
                .message(message)
                .build();
    }
}
