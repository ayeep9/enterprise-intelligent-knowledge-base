-- ===================================================================
-- 32. 【P3-12】失败案例自动标签：为 kb_rag_query_history 增加 extra_json 扩展列
--
-- 【背景与前提校正】
--   P3-12 任务书要求在"复用 kb_rag_query_history 预留的 extra_json 字段"里存放
--   case_labels 字符串数组，并同时要求"禁止 DDL、不执行 ALTER"。
--   实测：该表建表脚本（db/29-rag-query-history.sql）与线上库**都没有 extra_json 列**
--   （真实列只有 id/user_id/kb_ids/query_text/top_k/min_score/search_mode/elapsed_ms/
--    status/chunk_count/chunk_summary/create_time），全仓亦无 extra_json / case_labels 任何痕迹。
--   两者不可同时成立，**已获用户明确授权**：允许一次性、幂等、可回滚地新增这一个扩展列。
--
-- 【本脚本内容】
--   ① 幂等新增 `extra_json` JSON NULL（查 information_schema 判断，已存在则跳过）
--   ② 自检：列定义 + 原有索引（确认索引未被改动）
--   ③ EXPLAIN 自检：JSON 数组筛选 + 时间范围仍然走原有时间索引（不新增索引）
--
-- 【边界】
--   * **只新增这一列**，不新增表、不删列、不改列类型、**不新增/不删除任何索引**；
--   * 不改动 `kb_rag_query_history` 任何既有业务字段；
--   * 标签只写入 `extra_json.case_labels`，既有字段（status/chunk_count/...）保持原语义。
--
-- 执行：mysql --default-character-set=utf8mb4 -h 127.0.0.1 -u <user> kb_db < db/32-rag-history-extra-json.sql
-- ===================================================================

SET @db := DATABASE();

-- -------------------------------------------------------------------
-- ① 幂等新增扩展列
-- -------------------------------------------------------------------
SET @sql := (SELECT IF(COUNT(1) = 0,
    'ALTER TABLE `kb_rag_query_history` ADD COLUMN `extra_json` JSON NULL COMMENT ''扩展字段：自动标签 {"case_labels":[...]}（P3-12；不参与核心业务字段）'' AFTER `chunk_summary`',
    'SELECT 1')
  FROM information_schema.COLUMNS
 WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'kb_rag_query_history' AND COLUMN_NAME = 'extra_json');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- -------------------------------------------------------------------
-- ② 自检：列定义（应看到 extra_json / json / YES / NULL + 注释）
-- -------------------------------------------------------------------
SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT, COLUMN_COMMENT
  FROM information_schema.COLUMNS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_rag_query_history'
 ORDER BY ORDINAL_POSITION;

-- 原有索引必须保持不变（应仍是 PRIMARY + 3 个 KEY，且不含 extra_json 相关索引）
SELECT INDEX_NAME, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) AS columns_in_index, NON_UNIQUE
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_rag_query_history'
 GROUP BY INDEX_NAME, NON_UNIQUE
 ORDER BY INDEX_NAME;

-- -------------------------------------------------------------------
-- ③ EXPLAIN 自检：标签筛选（JSON_CONTAINS）+ 强制时间范围
--
--    【实测结论（2026-10-18，本机 MySQL 8.0.28）】
--    * 本脚本执行时开发库仅 175 行，且总跨度 24h，因此**优化器选择 type=ALL 是成本最优的正常结果**
--      （cost 20.50 ≈ 全表扫描；1 分钟窄窗仍是 ALL），不是索引失效——加/不加标签条件，
--      type / key / rows / filtered / Extra 完全一致，标签条件只体现为 `Using where` 的残余过滤。
--    * 规模验证（会话级 TEMPORARY TABLE，5000 行 / 60 天，不落任何持久表）结果：
--        - 1 天窗口 + 标签：type=range, key=idx_rag_history_create_time, rows=169, Using index condition; Using where
--        - 同窗口无标签   ：type=range, key=idx_rag_history_create_time（仅 Extra 少了 index condition）
--        - 分页形态 ORDER BY create_time DESC LIMIT 20 + 标签：
--              type=range + `Backward index scan`（倒序扫描 + LIMIT 提前终止，无 filesort）
--        - 多标签 OR（JSON_CONTAINS OR JSON_CONTAINS）：仍 type=range，同一索引
--      => 标签筛选是"索引兼容的残余过滤"，不引入新访问路径、不引入 filesort、**无需新增索引**。
--    * JSON_CONTAINS 边界（实测）：extra_json 为 NULL → 结果 NULL（WHERE 视为不匹配，存量行天然被排除）；
--      extra_json='{}' → NULL；命中 → 1；未命中 → 0；
--      **case_labels 若为标量字符串（脏数据）同样返回 1**，故业务 SQL 统一加
--      `JSON_TYPE(extra_json->'$.case_labels') = 'ARRAY'` 守护，与 P3-10 的 JSON 校验口径一致。
-- -------------------------------------------------------------------
EXPLAIN
SELECT h.id, h.query_text, h.extra_json
  FROM kb_rag_query_history h
 WHERE h.create_time >= '2026-10-01 00:00:00'
   AND h.create_time <= '2026-10-15 23:59:59'
   AND JSON_CONTAINS(h.extra_json, '"no_chunk_retrieved"', '$.case_labels');

-- 说明：extra_json 为 NULL 的历史行（P3-12 之前写入的存量数据）不匹配任何标签筛选，
-- 这是预期行为——标签只对打标之后的新记录生效，不回填存量（避免误标）。

-- ===================================================================
-- ROLLBACK（回滚脚本：按需执行；回滚后标签能力失效，但既有字段与数据不受影响）
-- ===================================================================
-- ALTER TABLE `kb_rag_query_history` DROP COLUMN `extra_json`;
