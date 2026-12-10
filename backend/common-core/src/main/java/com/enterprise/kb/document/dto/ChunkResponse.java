package com.enterprise.kb.document.dto;

import com.enterprise.kb.document.entity.KbChunk;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;

/**
 * 切片响应。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
@Schema(description = "文档切片")
public class ChunkResponse {

    /** 切片ID */
    private final Long id;

    /** 所属文档ID */
    private final Long docId;

    /** 切片序号，从 0 开始 */
    private final Integer chunkIndex;

    /** 切片正文 */
    private final String content;

    /** 正文字符数 */
    private final Integer contentLength;

    /** 起始字符偏移（含） */
    private final Integer charStart;

    /** 结束字符偏移（不含） */
    private final Integer charEnd;

    /** 估算 token 数 */
    private final Integer tokenCount;

    /** 向量化状态：0=待向量化，1=已向量化，2=失败 */
    private final Integer vectorStatus;

    /** 创建时间 */
    private final LocalDateTime createTime;

    /**
     * 由实体构建响应。
     *
     * @param chunk 切片实体
     * @return 切片响应
     */
    public static ChunkResponse of(KbChunk chunk) {
        return ChunkResponse.builder()
                .id(chunk.getId())
                .docId(chunk.getDocId())
                .chunkIndex(chunk.getChunkIndex())
                .content(chunk.getContent())
                .contentLength(chunk.getContentLength())
                .charStart(chunk.getCharStart())
                .charEnd(chunk.getCharEnd())
                .tokenCount(chunk.getTokenCount())
                .vectorStatus(chunk.getVectorStatus())
                .createTime(chunk.getCreateTime())
                .build();
    }
}
