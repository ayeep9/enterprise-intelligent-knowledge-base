-- ===================================================================
-- 05. 逻辑删除与唯一索引冲突修复（P1-④）
--
-- 【背景：单体开发的经典坑，分布式下概率更高】
--   kb_knowledge_base 使用逻辑删除（deleted=1 的行仍然留在表内），而唯一索引
--   uk_kb_owner_name(owner_id, name) 只包含"所属用户 + 名称"，不含删除标记。
--   于是：创建「年度制度」→ 逻辑删除 → 再次创建同名知识库，INSERT 会撞上那条
--   已删除的同名残留行，MySQL 直接报 1062 Duplicate entry。
--   单体开发时人工重试就能绕开（换个名字即可），一旦进入分布式/并发创建场景
--   （多实例、重试、消息重放），冲突概率与排查成本都会显著上升。
--
-- 【方案：让唯一索引只约束"存活行"】
--   新增生成列 alive_name = IF(deleted = 0, name, NULL)，唯一索引建在
--   (owner_id, alive_name) 上：
--     * 存活行  → alive_name = name  → 同一 owner 下名称仍然唯一（核心约束不丢）；
--     * 已删除行 → alive_name = NULL  → MySQL 唯一索引不约束 NULL，
--       因此同一名称可以保留任意多条历史已删除记录，重复"删除 → 再创建"不再冲突。
--
-- 【为什么不用 (owner_id, name, delete_time) 直接做唯一索引】
--   因为 MySQL 唯一索引同样不约束 NULL：未删除行的 delete_time 全是 NULL，
--   于是"同一 owner 下同名"的多个存活知识库会互相不冲突——把最核心的
--   "名称唯一"约束直接丢掉。所以 delete_time 只作为审计字段（未删除为 NULL），
--   真正参与唯一约束的是"存活行才取值"的生成列。
--
-- 【幂等性】
--   每一步都先查 information_schema 再执行，因此本脚本：
--     * 可在已有库上重复执行（用于升级存量环境）；
--     * 在全新建库（01-schema.sql 已含新结构）上执行时自动跳过，docker initdb 不会报错。
--
-- 【回滚】
--   ALTER TABLE kb_knowledge_base DROP INDEX uk_kb_owner_alive_name;
--   ALTER TABLE kb_knowledge_base ADD UNIQUE KEY uk_kb_owner_name (owner_id, name);
--   ALTER TABLE kb_knowledge_base DROP COLUMN alive_name;
--   ALTER TABLE kb_knowledge_base DROP COLUMN delete_time;
--   （回滚前必须先清理同名历史行，否则重建旧唯一索引会失败）
-- ===================================================================

-- -------------------------------------------------------------------
-- 1) 新增 delete_time（审计：未删除为 NULL）
-- -------------------------------------------------------------------
SET @col_exists := (SELECT COUNT(*) FROM information_schema.COLUMNS
                    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_knowledge_base'
                      AND COLUMN_NAME = 'delete_time');
SET @ddl := IF(@col_exists = 0,
    'ALTER TABLE `kb_knowledge_base` ADD COLUMN `delete_time` DATETIME(3) NULL DEFAULT NULL COMMENT ''逻辑删除时间：NULL=未删除''',
    'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- -------------------------------------------------------------------
-- 2) 回填存量已删除行：用 update_time 作为近似删除时刻（幂等：只补 NULL）
-- -------------------------------------------------------------------
UPDATE `kb_knowledge_base`
   SET `delete_time` = `update_time`
 WHERE `deleted` = 1
   AND `delete_time` IS NULL;

-- -------------------------------------------------------------------
-- 3) 新增存活行生成列 alive_name（已删除行为 NULL，从而不参与唯一约束）
-- -------------------------------------------------------------------
SET @col_exists := (SELECT COUNT(*) FROM information_schema.COLUMNS
                    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_knowledge_base'
                      AND COLUMN_NAME = 'alive_name');
SET @ddl := IF(@col_exists = 0,
    'ALTER TABLE `kb_knowledge_base` ADD COLUMN `alive_name` VARCHAR(128) GENERATED ALWAYS AS (IF(`deleted` = 0, `name`, NULL)) STORED COMMENT ''存活行名称：已删除为 NULL，供唯一索引只约束存活行''',
    'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- -------------------------------------------------------------------
-- 4) 先建新的唯一索引（保证整个过程始终存在唯一约束），再删旧的
-- -------------------------------------------------------------------
SET @idx_exists := (SELECT COUNT(*) FROM information_schema.STATISTICS
                    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_knowledge_base'
                      AND INDEX_NAME = 'uk_kb_owner_alive_name');
SET @ddl := IF(@idx_exists = 0,
    'ALTER TABLE `kb_knowledge_base` ADD UNIQUE KEY `uk_kb_owner_alive_name` (`owner_id`, `alive_name`)',
    'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @idx_exists := (SELECT COUNT(*) FROM information_schema.STATISTICS
                    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_knowledge_base'
                      AND INDEX_NAME = 'uk_kb_owner_name');
SET @ddl := IF(@idx_exists > 0,
    'ALTER TABLE `kb_knowledge_base` DROP INDEX `uk_kb_owner_name`',
    'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- -------------------------------------------------------------------
-- 5) 结果自检（应看到 uk_kb_owner_alive_name，且 uk_kb_owner_name 已不存在）
-- -------------------------------------------------------------------
SELECT INDEX_NAME, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) AS columns_in_index, NON_UNIQUE
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_knowledge_base'
 GROUP BY INDEX_NAME, NON_UNIQUE
 ORDER BY INDEX_NAME;
