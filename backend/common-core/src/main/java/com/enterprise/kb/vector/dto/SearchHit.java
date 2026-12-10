package com.enterprise.kb.vector.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

/**
 * 单条检索命中结果。
 *
 * <p>同时返回切片正文与它的字符偏移：正文用于直接展示或喂给大模型，
 * 偏移用于在原文中定位（阶段 6/7 的引用溯源会用到）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
@Schema(description = "检索命中项")
public class SearchHit {

    /** 切片ID */
    private final Long chunkId;

    /** 切片序号 */
    private final Integer chunkIndex;

    /** 相似度分值（COSINE，越大越相似） */
    private final Float score;

    /** 切片正文 */
    private final String content;

    /** 在原文中的起始字符偏移 */
    private final Integer charStart;

    /** 在原文中的结束字符偏移 */
    private final Integer charEnd;

    /** 文档ID */
    private final Long docId;

    /** 文档名 */
    private final String docName;

    /** 知识库ID */
    private final Long kbId;

    /** 知识库名 */
    private final String kbName;
}
