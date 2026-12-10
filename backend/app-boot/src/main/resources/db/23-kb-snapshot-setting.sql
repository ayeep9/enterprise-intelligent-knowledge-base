-- ===================================================================
-- 23. 【P2-23】知识库级快照策略：三个配置列 + 索引
--
-- 【背景】
--   P2-21 建立了文档历史版本快照、P2-22 建立了全局清理策略，但**所有知识库共用一套配置**：
--   隐私库可能希望"不留历史版本"，归档库可能希望"保留更久/更多版本"。
--   P2-23 让每个知识库可以独立配置（并覆盖全局默认）。
--
-- 【三列语义】
--   snapshot_max_count    单文档最大快照数；NULL = 继承全局 kb.doc.snapshot.max-count-per-doc
--   snapshot_retain_days  快照保留天数；  NULL = 继承全局 kb.doc.snapshot.retain-days
--   snapshot_enabled      是否开启文档快照；1 = 开启（默认），0 = 关闭
--                         —— 关闭后该知识库下**所有文档更新都不生成任何快照**
--
-- 【幂等性】逐列/逐索引查 information_schema 再执行（与 db/05、db/20、db/22 同一范式）；
--   存量行由 DEFAULT 1 自动补齐 snapshot_enabled=1（即"默认开启"，与升级前行为一致）。
--
-- 【回滚】见文件末尾 ROLLBACK 段落。
--
-- 执行：mysql --default-character-set=utf8mb4 -h 127.0.0.1 -u <user> kb_db < db/23-kb-snapshot-setting.sql
-- ===================================================================

-- -------------------------------------------------------------------
-- 1) snapshot_max_count
-- -------------------------------------------------------------------
SET @col_exists := (SELECT COUNT(*) FROM information_schema.COLUMNS
                    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_knowledge_base'
                      AND COLUMN_NAME = 'snapshot_max_count');
SET @ddl := IF(@col_exists = 0,
    'ALTER TABLE `kb_knowledge_base` ADD COLUMN `snapshot_max_count` INT DEFAULT NULL COMMENT ''单文档最大快照数，NULL 使用全局配置'' AFTER `status`',
    'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- -------------------------------------------------------------------
-- 2) snapshot_retain_days
-- -------------------------------------------------------------------
SET @col_exists := (SELECT COUNT(*) FROM information_schema.COLUMNS
                    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_knowledge_base'
                      AND COLUMN_NAME = 'snapshot_retain_days');
SET @ddl := IF(@col_exists = 0,
    'ALTER TABLE `kb_knowledge_base` ADD COLUMN `snapshot_retain_days` INT DEFAULT NULL COMMENT ''快照保留天数，NULL 使用全局配置'' AFTER `snapshot_max_count`',
    'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- -------------------------------------------------------------------
-- 3) snapshot_enabled（默认 1：升级后行为与升级前一致——都生成快照）
-- -------------------------------------------------------------------
SET @col_exists := (SELECT COUNT(*) FROM information_schema.COLUMNS
                    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_knowledge_base'
                      AND COLUMN_NAME = 'snapshot_enabled');
SET @ddl := IF(@col_exists = 0,
    'ALTER TABLE `kb_knowledge_base` ADD COLUMN `snapshot_enabled` TINYINT(1) NOT NULL DEFAULT 1 COMMENT ''是否开启文档快照，1开启 0关闭'' AFTER `snapshot_retain_days`',
    'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- -------------------------------------------------------------------
-- 4) 索引 idx_kb_snapshot_setting(snapshot_enabled)
--    用途：清理任务需要"按开关筛选知识库"，该列基数低（0/1），
--    单列索引主要用于把"关闭快照的知识库"快速捞出，避免全表扫描。
-- -------------------------------------------------------------------
SET @idx_exists := (SELECT COUNT(DISTINCT INDEX_NAME) FROM information_schema.STATISTICS
                    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_knowledge_base'
                      AND INDEX_NAME = 'idx_kb_snapshot_setting');
SET @ddl := IF(@idx_exists = 0,
    'ALTER TABLE `kb_knowledge_base` ADD KEY `idx_kb_snapshot_setting` (`snapshot_enabled`)',
    'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- -------------------------------------------------------------------
-- 5) 自检：三列 + 索引；以及"已存在知识库的开关分布"（应全部为 1）
-- -------------------------------------------------------------------
SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT
  FROM information_schema.COLUMNS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_knowledge_base'
   AND COLUMN_NAME IN ('snapshot_max_count', 'snapshot_retain_days', 'snapshot_enabled')
 ORDER BY ORDINAL_POSITION;

SELECT INDEX_NAME, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) AS columns_in_index, NON_UNIQUE
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_knowledge_base'
   AND INDEX_NAME = 'idx_kb_snapshot_setting'
 GROUP BY INDEX_NAME, NON_UNIQUE;

SELECT COUNT(1) AS total_kb,
       SUM(CASE WHEN snapshot_enabled = 1 THEN 1 ELSE 0 END) AS snapshot_on,
       SUM(CASE WHEN snapshot_enabled = 0 THEN 1 ELSE 0 END) AS snapshot_off,
       SUM(CASE WHEN snapshot_max_count IS NOT NULL OR snapshot_retain_days IS NOT NULL THEN 1 ELSE 0 END) AS customized
  FROM `kb_knowledge_base`;

-- ===================================================================
-- ROLLBACK（回滚脚本：按需执行）
-- ===================================================================
-- SET @ddl := 'ALTER TABLE `kb_knowledge_base` DROP INDEX `idx_kb_snapshot_setting`';
-- PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;
-- SET @ddl := 'ALTER TABLE `kb_knowledge_base` DROP COLUMN `snapshot_enabled`';
-- PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;
-- SET @ddl := 'ALTER TABLE `kb_knowledge_base` DROP COLUMN `snapshot_retain_days`';
-- PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;
-- SET @ddl := 'ALTER TABLE `kb_knowledge_base` DROP COLUMN `snapshot_max_count`';
-- PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;
-- （回滚后所有知识库回到"共用全局策略"，已产生的快照不受影响）
