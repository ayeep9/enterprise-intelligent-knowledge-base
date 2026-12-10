package com.enterprise.kb.vector.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.enterprise.kb.document.entity.KbChunk;
import com.enterprise.kb.document.mapper.KbChunkMapper;
import com.enterprise.kb.infrastructure.async.AsyncConfig;
import com.enterprise.kb.vector.config.EmbeddingProperties;
import com.enterprise.kb.vector.embedding.EmbeddingClient;
import com.enterprise.kb.vector.store.ChunkVector;
import com.enterprise.kb.vector.store.VectorStore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 向量化的异步执行者。
 *
 * <p>流程：捞出待向量化切片 → 按批调用 Embedding → 写入 Milvus → 更新切片状态。</p>
 *
 * <p><b>为什么以"批次"为失败边界</b>：一次批量 Embedding 失败时，
 * 只把该批切片标记为失败并继续处理后续批次，而不是让整个任务中断。
 * 这样单次网络抖动不会导致一个几百片的文档"全军覆没"，
 * 用户重新触发时也只需要重试失败的那部分。</p>
 *
 * <p><b>文本全部取自 MySQL 而非向量库</b>：向量库只存 ID 与向量，
 * 保证两台存储之间不会出现"哪份文本才是最新的"的歧义。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class VectorizationWorker {

    private final KbChunkMapper chunkMapper;
    private final EmbeddingClient embeddingClient;
    private final VectorStore vectorStore;
    private final EmbeddingProperties embeddingProperties;

    /**
     * 异步向量化某个文档的全部待处理切片。
     *
     * @param documentId 文档ID
     */
    @Async(AsyncConfig.VECTORIZE_EXECUTOR)
    public void vectorizeDocumentAsync(Long documentId) {
        List<KbChunk> chunks = chunkMapper.selectList(Wrappers.<KbChunk>lambdaQuery()
                .eq(KbChunk::getDocId, documentId)
                .ne(KbChunk::getVectorStatus, KbChunk.VECTOR_STATUS_DONE)
                .orderByAsc(KbChunk::getChunkIndex));
        vectorize(chunks, "document:" + documentId);
    }

    /**
     * 【P6-02/D7】同步重建单个文档的向量，供回收站恢复使用。
     *
     * <p><b>为什么不复用 {@link #vectorizeDocumentAsync}</b>：恢复是用户点了"恢复"之后
     * 需要立即得到结果的动作，接口要能明确回答"向量是否回填成功"。异步执行时
     * 接口只能返回"已排队"，恢复后的文档会在一段时间内检索不到，体验上仍是"空壳"。
     * 切片文本在删除时已保留，因此同步重建只是一次 Embedding + 一次 upsert，开销可控。</p>
     *
     * @param documentId 文档ID
     * @return true = 全部切片向量已就绪（含本就无需处理的情况）
     */
    public boolean revectorizeDocument(Long documentId) {
        List<KbChunk> chunks = chunkMapper.selectList(Wrappers.<KbChunk>lambdaQuery()
                .eq(KbChunk::getDocId, documentId)
                .ne(KbChunk::getVectorStatus, KbChunk.VECTOR_STATUS_DONE)
                .orderByAsc(KbChunk::getChunkIndex));
        if (chunks.isEmpty()) {
            log.info("恢复向量化：没有待处理切片 | documentId={}", documentId);
            return true;
        }
        vectorize(chunks, "restore-document:" + documentId);
        Long pending = chunkMapper.selectCount(Wrappers.<KbChunk>lambdaQuery()
                .eq(KbChunk::getDocId, documentId)
                .ne(KbChunk::getVectorStatus, KbChunk.VECTOR_STATUS_DONE));
        boolean ready = pending == null || pending == 0L;
        log.info("恢复向量化结束 | documentId={} | 待处理={} | 回填完成={}",
                documentId, chunks.size(), ready);
        return ready;
    }

    /**
     * 异步向量化某个知识库下限定数量的待处理切片。
     *
     * @param kbId  知识库ID
     * @param limit 本次最多处理的切片数（避免一次任务过大）
     */
    @Async(AsyncConfig.VECTORIZE_EXECUTOR)
    public void vectorizeKnowledgeBaseAsync(Long kbId, int limit) {
        List<KbChunk> chunks = chunkMapper.selectList(Wrappers.<KbChunk>lambdaQuery()
                .eq(KbChunk::getKbId, kbId)
                .ne(KbChunk::getVectorStatus, KbChunk.VECTOR_STATUS_DONE)
                .orderByAsc(KbChunk::getDocId)
                .orderByAsc(KbChunk::getChunkIndex)
                .last("limit " + Math.max(1, limit)));
        vectorize(chunks, "knowledge-base:" + kbId);
    }

    /**
     * 执行向量化。
     *
     * @param chunks 待处理切片
     * @param scope  作用范围（仅用于日志）
     */
    private void vectorize(List<KbChunk> chunks, String scope) {
        if (chunks == null || chunks.isEmpty()) {
            log.info("没有待向量化的切片，跳过 | scope={}", scope);
            return;
        }
        long startAt = System.currentTimeMillis();
        int batchSize = Math.max(1, embeddingProperties.getBatchSize());
        int successCount = 0;
        int failedCount = 0;

        for (int from = 0; from < chunks.size(); from += batchSize) {
            int to = Math.min(from + batchSize, chunks.size());
            List<KbChunk> batch = chunks.subList(from, to);
            try {
                // 切片器保证正文非空（min-content-chars），此处不再做空值兜底
                List<String> texts = batch.stream().map(KbChunk::getContent).toList();
                List<float[]> vectors = embeddingClient.embedBatch(texts);
                if (vectors.size() != batch.size()) {
                    throw new IllegalStateException("Embedding 返回数量与请求不一致：请求 "
                            + batch.size() + "，返回 " + vectors.size());
                }

                List<ChunkVector> chunkVectors = new ArrayList<>(batch.size());
                for (int i = 0; i < batch.size(); i++) {
                    KbChunk chunk = batch.get(i);
                    chunkVectors.add(new ChunkVector(chunk.getId(), chunk.getKbId(),
                            chunk.getDocId(), chunk.getChunkIndex(), vectors.get(i)));
                }
                vectorStore.upsertChunks(chunkVectors);
                updateVectorStatus(batch, KbChunk.VECTOR_STATUS_DONE);
                successCount += batch.size();
            } catch (Exception ex) {
                // 单批失败不影响其余批次：记录原因并标记该批为失败，便于只重试失败部分
                log.error("向量化批次失败 | scope={} | 批次范围=[{}, {}) | reason={}",
                        scope, from, to, ex.getMessage(), ex);
                updateVectorStatus(batch, KbChunk.VECTOR_STATUS_FAILED);
                failedCount += batch.size();
            }
        }

        log.info("向量化任务结束 | scope={} | 成功={} | 失败={} | provider={} | 耗时={}ms",
                scope, successCount, failedCount, embeddingClient.providerName(),
                System.currentTimeMillis() - startAt);
    }

    /**
     * 批量更新切片的向量化状态。
     *
     * @param chunks 切片
     * @param status 目标状态
     */
    private void updateVectorStatus(List<KbChunk> chunks, int status) {
        List<Long> ids = chunks.stream().map(KbChunk::getId).toList();
        if (ids.isEmpty()) {
            return;
        }
        chunkMapper.update(null, Wrappers.<KbChunk>lambdaUpdate()
                .in(KbChunk::getId, ids)
                .set(KbChunk::getVectorStatus, status));
    }
}
