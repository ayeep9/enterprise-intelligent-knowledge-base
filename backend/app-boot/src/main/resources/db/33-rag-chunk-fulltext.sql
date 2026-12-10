-- ===================================================================
-- 33. 【P3-16】混合检索：为 kb_chunk.content 增加 MySQL 原生全文索引（ngram 分词）
--
-- 【为什么是"新增索引"而不是"新建表/新建存储"】
--   P3-16 要求 BM25 关键词召回，但禁止引入 Elasticsearch 等额外中间件。
--   MySQL 8.0 自带 InnoDB 全文索引 + ngram 解析器（本机实测 PLUGIN_STATUS = ACTIVE），
--   可以直接在既有 kb_chunk.content 上做 MATCH ... AGAINST，零新增依赖。
--
-- 【边界】
--   * **只新增一个 FULLTEXT 索引**，不新增表、不新增/修改/删除任何列；
--   * 不改动 kb_chunk 既有索引（PRIMARY / uk_chunk_doc_index / idx_chunk_kb /
--     idx_chunk_doc / idx_chunk_vector_status 必须原样保留）；
--   * 本索引只被 BM25 一路使用；纯向量模式（默认）完全不触碰它，
--     因此即使索引缺失，存量检索行为也不受影响。
--
-- 【与前置过滤的关系】
--   BM25 查询会在同一条 SQL 内 JOIN kb_document / kb_knowledge_base 做前置过滤
--   （d.deleted = 0 AND d.status = 2 AND k.deleted = 0），
--   把"已删除/未解析成功/知识库已删除"的脏数据挡在召回之外，减少无效命中。
--
-- 执行：mysql --default-character-set=utf8mb4 -h 127.0.0.1 -u <user> kb_db < db/33-rag-chunk-fulltext.sql
-- ===================================================================

SET @db := DATABASE();

-- -------------------------------------------------------------------
-- ① 幂等新增全文索引（已存在则跳过）
--
--   WITH PARSER ngram：中文没有空格分词，默认解析器会把整句当成一个词，
--   BM25 基本不可用；ngram 按 n 元组（默认 ngram_token_size=2）切分，
--   才能对"知识库检索"这类中文查询产生有效命中。
-- -------------------------------------------------------------------
SET @sql := (SELECT IF(COUNT(1) = 0,
    'ALTER TABLE `kb_chunk` ADD FULLTEXT INDEX `ft_chunk_content` (`content`) WITH PARSER ngram',
    'SELECT 1')
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'kb_chunk' AND INDEX_NAME = 'ft_chunk_content');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- -------------------------------------------------------------------
-- ② 自检：索引清单（应看到 ft_chunk_content 为 FULLTEXT，且原有 5 个索引保持不变）
-- -------------------------------------------------------------------
SELECT INDEX_NAME,
       INDEX_TYPE,
       GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) AS columns_in_index,
       NON_UNIQUE
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_chunk'
 GROUP BY INDEX_NAME, INDEX_TYPE, NON_UNIQUE
 ORDER BY INDEX_NAME;

-- 原有索引必须仍然存在（缺任何一个都说明脚本执行有误；应为 5 个）
SELECT COUNT(DISTINCT INDEX_NAME) AS legacy_index_count
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_chunk'
   AND INDEX_NAME IN ('PRIMARY', 'uk_chunk_doc_index', 'idx_chunk_kb', 'idx_chunk_doc', 'idx_chunk_vector_status');

-- -------------------------------------------------------------------
-- ③ 自检：BM25 可用性（命中条数 > 0 说明 ngram 分词与索引都生效）
--   注：命中条数依赖库内数据——本机开发库切片正文为英文样例
--   （"Article N of the employee handbook ..."），故用 handbook 探测；
--   若库内是中文语料，把查询词换成中文实词（如"知识库"）即可。
-- -------------------------------------------------------------------
SELECT COUNT(1) AS bm25_hit_rows
  FROM kb_chunk c
 WHERE MATCH(c.content) AGAINST('handbook' IN NATURAL LANGUAGE MODE);

-- -------------------------------------------------------------------
-- ④ EXPLAIN 自检：BM25 一路的真实查询形态（全文索引 + 前置过滤 JOIN）
--
--   【预期】kb_chunk 走 ft_chunk_content（type=fulltext），
--   kb_document / kb_knowledge_base 走 PRIMARY 的 eq_ref。
--   若 kb_chunk 变成 ALL，通常说明查询串没有产生任何 ngram token（例如单字查询）。
-- -------------------------------------------------------------------
EXPLAIN
SELECT c.id, c.doc_id, c.kb_id, c.content,
       MATCH(c.content) AGAINST('annual leave' IN NATURAL LANGUAGE MODE) AS score
  FROM kb_chunk c
  JOIN kb_document d ON d.id = c.doc_id AND d.deleted = 0 AND d.status = 2
  JOIN kb_knowledge_base k ON k.id = c.kb_id AND k.deleted = 0
 WHERE c.kb_id IN (2102347218228482050)
   AND MATCH(c.content) AGAINST('annual leave' IN NATURAL LANGUAGE MODE)
 ORDER BY score DESC, c.id ASC
 LIMIT 20;

-- ===================================================================
-- ROLLBACK（回滚脚本：按需执行；回滚后 BM25 一路不可用，
--           把 kb.rag.hybrid.enabled 置 false 即回到纯向量，业务不受影响）
-- ===================================================================
-- ALTER TABLE `kb_chunk` DROP INDEX `ft_chunk_content`;
