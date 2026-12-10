-- ===================================================================
-- 25. 【P2-25】文档快照版本对比：数据库校验脚本（**只读，不产生任何变更**）
--
-- 【说明：本次没有数据库变更】
--   快照对比是"纯计算 + 只读查询"能力：
--     * 对比只读 kb_doc_snapshot（P2-21 建表，含 uk_doc_version(doc_id, version) 与 idx_snapshot_kb_time）；
--     * 审计复用既有的 sys_operation_audit_log（P2-14 建表，P2-20 起带 kb_id/doc_id）；
--     * 权限复用既有的 doc:snapshot:list（P2-21 已建，id 73）——需求明确"校验当前用户 doc:snapshot:list 权限"，
--       因此本阶段**没有新增权限码**；
--     * 配置项 kb.doc.snapshot.compare.max-length 只存在于 application.yml，不落库。
--   因此按"数据库新增仅考虑新建辅助表"的约束，本阶段不新建表、不加字段、不加索引。
--
--   本脚本的作用是**上线前自检**：确认对比能力依赖的表/列/索引齐备，并且**可重复执行**
--   （全部是 SELECT，天然幂等，重复执行结果一致、不写入任何数据）。
--
-- 执行：mysql --default-character-set=utf8mb4 -h 127.0.0.1 -u <user> kb_db < db/25-doc-snapshot-compare-check.sql
-- ===================================================================

-- -------------------------------------------------------------------
-- 1) 对比依赖的快照表结构（应有 doc_id/kb_id/version/doc_content 等列）
-- -------------------------------------------------------------------
SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE
  FROM information_schema.COLUMNS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_doc_snapshot'
 ORDER BY ORDINAL_POSITION;

-- -------------------------------------------------------------------
-- 2) 对比依赖的索引：跨文档校验与同文档取版本要靠 uk_doc_version
-- -------------------------------------------------------------------
SELECT INDEX_NAME, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) AS columns_in_index, NON_UNIQUE
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_doc_snapshot'
 GROUP BY INDEX_NAME, NON_UNIQUE
 ORDER BY INDEX_NAME;

-- -------------------------------------------------------------------
-- 3) 审计表结构（对比审计写入 SNAPSHOT_COMPARE，需要 action / kb_id / doc_id 列）
-- -------------------------------------------------------------------
SELECT COLUMN_NAME, COLUMN_TYPE
  FROM information_schema.COLUMNS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sys_operation_audit_log'
   AND COLUMN_NAME IN ('action', 'module', 'result', 'kb_id', 'doc_id', 'after_snapshot')
 ORDER BY ORDINAL_POSITION;

-- -------------------------------------------------------------------
-- 4) 权限自检：确认 doc:snapshot:list 已授予角色（对比接口复用它，不新增权限码）
-- -------------------------------------------------------------------
SELECT p.`perm_code` AS perm_code,
       p.`perm_name` AS perm_name,
       GROUP_CONCAT(rp.`role_id` ORDER BY rp.`role_id`) AS granted_role_ids
  FROM `sys_permission` p
  LEFT JOIN `sys_role_permission` rp ON rp.`permission_id` = p.`id`
 WHERE p.`perm_code` = 'doc:snapshot:list'
 GROUP BY p.`perm_code`, p.`perm_name`;

-- -------------------------------------------------------------------
-- 5) 数据规模参考：有多少文档拥有 ≥2 个版本（即"可对比"的文档）
--    仅作容量评估，不修改任何数据
-- -------------------------------------------------------------------
SELECT COUNT(1) AS comparable_documents
  FROM (SELECT doc_id FROM kb_doc_snapshot GROUP BY doc_id HAVING COUNT(1) >= 2) t;

SELECT COUNT(1) AS snapshot_rows,
       COUNT(DISTINCT doc_id) AS documents,
       MAX(CHAR_LENGTH(doc_content)) AS max_content_chars
  FROM kb_doc_snapshot;
