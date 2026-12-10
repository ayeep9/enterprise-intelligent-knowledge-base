package com.enterprise.kb.document.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.enterprise.kb.document.chunk.TokenEstimator;
import com.enterprise.kb.document.entity.KbChunk;
import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.mapper.KbChunkMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 【P2-21】文档正文读写（切片的唯一出入口）。
 *
 * <p><b>为什么需要它</b>：本项目文档正文存在 {@code kb_chunk.content}（解析产生的切片），
 * {@code kb_document} 只有元数据。P2-21 的"文档内容更新"与"版本回滚"都要<b>读写整篇正文</b>，
 * 若两处各自拼装/替换切片，口径迟早会漂移。因此把"取全文/换全文"收敛到这一个组件，
 * {@code DocumentService}（更新）与 {@code DocSnapshotService}（回滚）共用。</p>
 *
 * <p><b>拼接口径</b>：按 {@code chunk_index} 升序，切片之间用换行符连接。
 * 切片本身带重叠（{@code RecursiveOverlapChunker}），所以拼接结果不是原文件的字节级还原，
 * 而是"可读、可回滚的完整正文"——这正是快照需要的语义（基础版本快照不做字节级重建）。</p>
 *
 * <p><b>换全文的副作用（必须知道）</b>：替换切片会把切片的向量化状态重置为"待向量化"，
 * 但<b>不会重建向量库</b>（题目明确"不存储向量，向量不回滚"）。也就是说，
 * 更新正文后检索侧仍是旧向量，需要重新解析/向量化才能对齐——这是本阶段的已知边界，
 * 已在交付文档的"风险边界"中写明。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DocumentTextStore {

    /** 切片拼接分隔符 */
    private static final String CHUNK_JOINER = "\n";

    private final KbChunkMapper chunkMapper;

    /**
     * 取文档全文（按切片顺序拼接）。
     *
     * @param docId 文档ID
     * @return 全文；没有切片时返回空串（不返回 null，便于直接落库/展示）
     */
    public String assembleText(Long docId) {
        List<KbChunk> chunks = listChunks(docId);
        if (chunks.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < chunks.size(); i++) {
            if (i > 0) {
                sb.append(CHUNK_JOINER);
            }
            sb.append(chunks.get(i).getContent() == null ? "" : chunks.get(i).getContent());
        }
        return sb.toString();
    }

    /**
     * 统计文档切片数。
     *
     * @param docId 文档ID
     * @return 切片数
     */
    public int countChunks(Long docId) {
        Long count = chunkMapper.selectCount(Wrappers.<KbChunk>lambdaQuery().eq(KbChunk::getDocId, docId));
        return count == null ? 0 : count.intValue();
    }

    /**
     * 用给定文本<b>替换</b>文档的全部切片。
     *
     * <p>文本为空/空白时只删除切片（相当于清空正文），不写入空切片。</p>
     *
     * @param document 文档实体（提供 docId/kbId）
     * @param text     新正文
     * @return 替换后的切片数（0 或 1）
     */
    public int replaceText(KbDocument document, String text) {
        int deleted = chunkMapper.delete(Wrappers.<KbChunk>lambdaQuery()
                .eq(KbChunk::getDocId, document.getId()));
        if (text == null || text.isBlank()) {
            log.info("文档正文已清空 | docId={} | 删除切片数={}", document.getId(), deleted);
            return 0;
        }
        KbChunk chunk = new KbChunk();
        chunk.setDocId(document.getId());
        chunk.setKbId(document.getKbId());
        chunk.setChunkIndex(0);
        chunk.setContent(text);
        chunk.setContentLength(text.length());
        chunk.setCharStart(0);
        chunk.setCharEnd(text.length());
        chunk.setTokenCount(TokenEstimator.estimate(text));
        chunk.setVectorStatus(KbChunk.VECTOR_STATUS_PENDING);
        chunkMapper.insert(chunk);
        log.info("文档正文已替换为单切片 | docId={} | 原切片数={} | 正文字符数={}",
                document.getId(), deleted, text.length());
        return 1;
    }

    /**
     * 查询文档切片（按序号升序）。
     *
     * @param docId 文档ID
     * @return 切片列表
     */
    private List<KbChunk> listChunks(Long docId) {
        return chunkMapper.selectList(Wrappers.<KbChunk>lambdaQuery()
                .eq(KbChunk::getDocId, docId)
                .orderByAsc(KbChunk::getChunkIndex));
    }
}
