package com.enterprise.kb.rag.dto;

import com.enterprise.kb.vector.dto.SearchHit;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * 混合检索结果项。
 *
 * <p>同时暴露三个分数而不是只给一个最终分：调参与排查时最重要的信息是
 * "这条结果是被向量拉上来的，还是被关键词拉上来的"。
 * 只给最终分会让权重调整变成盲调。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
@NoArgsConstructor(force = true)
@AllArgsConstructor
@Schema(description = "混合检索结果项")
public class RagChunk {

    /** 切片ID */
    private final Long chunkId;

    /** 切片在文档内的序号 */
    private final Integer chunkIndex;

    /** 文档ID */
    private final Long docId;

    /** 文档名 */
    private final String docName;

    /** 知识库ID */
    private final Long kbId;

    /** 知识库名 */
    private final String kbName;

    /** 切片正文 */
    private final String content;

    /** 在原文中的起始字符偏移 */
    private final Integer charStart;

    /** 在原文中的结束字符偏移 */
    private final Integer charEnd;

    /** 向量相似度（已裁剪到 [0,1]） */
    private final float vectorScore;

    /** 关键词命中度 [0,1] */
    private final double keywordScore;

    /** 混合后的最终得分，用于排序 */
    private final double score;

    /**
     * 由向量命中项构建。
     *
     * @param hit          向量检索命中项
     * @param vectorScore  裁剪后的向量分
     * @param keywordScore 关键词命中度
     * @param score        混合得分
     * @return 混合检索结果项
     */
    public static RagChunk of(SearchHit hit, float vectorScore, double keywordScore, double score) {
        return RagChunk.builder()
                .chunkId(hit.getChunkId())
                .chunkIndex(hit.getChunkIndex())
                .docId(hit.getDocId())
                .docName(hit.getDocName())
                .kbId(hit.getKbId())
                .kbName(hit.getKbName())
                .content(hit.getContent())
                .charStart(hit.getCharStart())
                .charEnd(hit.getCharEnd())
                .vectorScore(vectorScore)
                .keywordScore(keywordScore)
                .score(score)
                .build();
    }
}
