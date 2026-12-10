package com.enterprise.kb.rag.mapper;

import com.enterprise.kb.rag.dto.Bm25HitRow;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 【P3-16】BM25 关键词召回的 Mapper（MySQL 原生全文索引）。
 *
 * <p><b>前置过滤写在这条 SQL 里</b>：{@code kb_document.deleted = 0}、
 * {@code kb_document.status = 2}（解析成功）、{@code kb_knowledge_base.deleted = 0}
 * 三个条件与 INNER JOIN 一起生效——被删除的文档、没解析成功的文档、已删除的知识库，
 * 其切片根本不会进入全文检索，也就不占用候选名额，更不会把脏数据喂给后续融合。</p>
 *
 * <p><b>为什么用 NATURAL LANGUAGE MODE</b>：BOOLEAN MODE 会把 {@code + - > < ( ) ~ * "}
 * 当成查询语法，用户输入里的这些字符会导致语法错误或语义漂移（例如 {@code C++} 会被解析成
 * 非法表达式）。自然语言模式把整串当"词袋"，配合 ngram 解析器对中文也安全。</p>
 *
 * <p><b>依赖的索引</b>：{@code db/33-rag-chunk-fulltext.sql} 建立的
 * {@code ft_chunk_content}（FULLTEXT + ngram）。索引缺失时查询会退化为全表扫描并可能报错，
 * 但调用方 {@code Bm25Retriever} 已做异常兜底（降级为空结果，不影响向量一路）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Mapper
public interface RagChunkBm25Mapper {

    /**
     * 按 BM25 相关度召回分片。
     *
     * @param query 已清洗的查询串（非空、非空白）
     * @param kbIds 知识库范围（非空；调用方已做权限裁剪）
     * @param limit 返回条数上限
     * @return 命中行（按相关度降序；相关度 0 的行由调用方再过滤一次）
     */
    @Select("""
            <script>
            SELECT c.id            AS chunkId,
                   c.chunk_index   AS chunkIndex,
                   c.doc_id        AS docId,
                   c.kb_id         AS kbId,
                   d.file_name     AS docName,
                   k.name          AS kbName,
                   c.content       AS content,
                   c.char_start    AS charStart,
                   c.char_end      AS charEnd,
                   MATCH(c.content) AGAINST(#{query} IN NATURAL LANGUAGE MODE) AS score
              FROM kb_chunk c
              JOIN kb_document d
                ON d.id = c.doc_id
               AND d.deleted = 0
               AND d.status = 2
              JOIN kb_knowledge_base k
                ON k.id = c.kb_id
               AND k.deleted = 0
             WHERE c.kb_id IN
             <foreach collection="kbIds" item="kbId" open="(" separator="," close=")">
                 #{kbId}
             </foreach>
               AND MATCH(c.content) AGAINST(#{query} IN NATURAL LANGUAGE MODE)
             ORDER BY score DESC, c.id ASC
             LIMIT #{limit}
            </script>
            """)
    List<Bm25HitRow> search(@Param("query") String query,
                            @Param("kbIds") List<Long> kbIds,
                            @Param("limit") int limit);
}
