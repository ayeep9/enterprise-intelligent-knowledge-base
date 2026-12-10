package com.enterprise.kb.rag.dto;

import lombok.Getter;
import lombok.Setter;

/**
 * 【P3-16】BM25 召回的行映射对象。
 *
 * <p>为什么不直接映射成 {@code SearchHit}：{@code SearchHit} 是不可变对象
 * （final 字段 + {@code @Builder}，没有 setter），MyBatis 无法回填；
 * 而给它加 setter 会破坏"检索命中项不可变"这个既有约定。因此这里单独用可变行对象承接，
 * 由 {@code Bm25Retriever} 负责转换成 {@code SearchHit}。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
public class Bm25HitRow {

    /** 切片ID */
    private Long chunkId;

    /** 切片序号 */
    private Integer chunkIndex;

    /** 文档ID */
    private Long docId;

    /** 知识库ID */
    private Long kbId;

    /** 文档名 */
    private String docName;

    /** 知识库名 */
    private String kbName;

    /** 切片正文 */
    private String content;

    /** 原文起始偏移 */
    private Integer charStart;

    /** 原文结束偏移 */
    private Integer charEnd;

    /** MySQL 全文相关度（MATCH ... AGAINST 的打分） */
    private Double score;
}
