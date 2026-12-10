-- ===================================================================
-- 06. sys_user / sys_role / sys_permission 逻辑删除唯一键冲突修复
--
-- 【本质（与 kb_knowledge_base 同一问题）】
--   三张表都是逻辑删除（deleted=1 的行仍在表内），而唯一索引直接绑定业务名称/编码：
--     sys_user       uk_sys_user_username(username)
--     sys_role       uk_sys_role_code(role_code)
--     sys_permission uk_sys_permission_code(perm_code)
--   唯一索引看不到 deleted，已删除的残留行仍然占用名称位，于是"删除用户/角色/权限后
--   再建同名同编码"必然撞 1062。在并发创建、失败重试、消息重放场景下更易复现。
--
-- 【方案：复用知识库的 STORED 生成列，唯一索引只约束"存活行"】
--   为每张表新增存活行生成列（已删除为 NULL）：
--     sys_user       alive_username  = IF(deleted = 0, username,  NULL)
--     sys_role       alive_role_code = IF(deleted = 0, role_code, NULL)
--     sys_permission alive_perm_code = IF(deleted = 0, perm_code, NULL)
--   唯一索引改建在存活列上：存活行仍然唯一（核心约束不丢），已删除行为 NULL，
--   而 MySQL 唯一索引不约束 NULL → 同名/同编码的历史行可以无限保留。
--
--   ★ 注意：三张表的唯一键都是"全局唯一"（没有 owner_id/tenant_id 维度），
--     因此索引就是单列 (alive_xxx)，而不是 (owner_id, alive_xxx)。
--
--   另新增 delete_time（未删除为 NULL）记录删除时间，用于审计；
--   释放名称靠的是生成列，而不是 delete_time（详见 docs/p1/p1-05-sys-logic-del-unique-key.md）。
--
-- 【幂等性】每步先查 information_schema 再执行，可在存量库重复执行，
--   在全新建库（01-schema.sql 已含新结构）上自动跳过，docker initdb 不会报错。
--
-- 【回滚脚本】见文件末尾 "ROLLBACK" 段落（回滚前需先清理同名重复历史行）。
-- ===================================================================

-- ===================================================================
-- 1. sys_user —— uk_sys_user_username(username) → uk_sys_user_alive_username(alive_username)
-- ===================================================================
SET @c := (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE()
           AND TABLE_NAME = 'sys_user' AND COLUMN_NAME = 'delete_time');
SET @ddl := IF(@c = 0, 'ALTER TABLE `sys_user` ADD COLUMN `delete_time` DATETIME(3) NULL DEFAULT NULL COMMENT ''逻辑删除时间：NULL=未删除''', 'DO 0');
PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;

UPDATE `sys_user` SET `delete_time` = `update_time` WHERE `deleted` = 1 AND `delete_time` IS NULL;

SET @c := (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE()
           AND TABLE_NAME = 'sys_user' AND COLUMN_NAME = 'alive_username');
SET @ddl := IF(@c = 0, 'ALTER TABLE `sys_user` ADD COLUMN `alive_username` VARCHAR(64) GENERATED ALWAYS AS (IF(`deleted` = 0, `username`, NULL)) STORED COMMENT ''存活行登录名：已删除为 NULL，供唯一索引只约束存活行''', 'DO 0');
PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;

SET @c := (SELECT COUNT(DISTINCT INDEX_NAME) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE()
           AND TABLE_NAME = 'sys_user' AND INDEX_NAME = 'uk_sys_user_alive_username');
SET @ddl := IF(@c = 0, 'ALTER TABLE `sys_user` ADD UNIQUE KEY `uk_sys_user_alive_username` (`alive_username`)', 'DO 0');
PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;

SET @c := (SELECT COUNT(DISTINCT INDEX_NAME) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE()
           AND TABLE_NAME = 'sys_user' AND INDEX_NAME = 'uk_sys_user_username');
SET @ddl := IF(@c > 0, 'ALTER TABLE `sys_user` DROP INDEX `uk_sys_user_username`', 'DO 0');
PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;

-- ===================================================================
-- 2. sys_role —— uk_sys_role_code(role_code) → uk_sys_role_alive_code(alive_role_code)
-- ===================================================================
SET @c := (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE()
           AND TABLE_NAME = 'sys_role' AND COLUMN_NAME = 'delete_time');
SET @ddl := IF(@c = 0, 'ALTER TABLE `sys_role` ADD COLUMN `delete_time` DATETIME(3) NULL DEFAULT NULL COMMENT ''逻辑删除时间：NULL=未删除''', 'DO 0');
PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;

UPDATE `sys_role` SET `delete_time` = `update_time` WHERE `deleted` = 1 AND `delete_time` IS NULL;

SET @c := (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE()
           AND TABLE_NAME = 'sys_role' AND COLUMN_NAME = 'alive_role_code');
SET @ddl := IF(@c = 0, 'ALTER TABLE `sys_role` ADD COLUMN `alive_role_code` VARCHAR(64) GENERATED ALWAYS AS (IF(`deleted` = 0, `role_code`, NULL)) STORED COMMENT ''存活行角色编码：已删除为 NULL，供唯一索引只约束存活行''', 'DO 0');
PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;

SET @c := (SELECT COUNT(DISTINCT INDEX_NAME) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE()
           AND TABLE_NAME = 'sys_role' AND INDEX_NAME = 'uk_sys_role_alive_code');
SET @ddl := IF(@c = 0, 'ALTER TABLE `sys_role` ADD UNIQUE KEY `uk_sys_role_alive_code` (`alive_role_code`)', 'DO 0');
PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;

SET @c := (SELECT COUNT(DISTINCT INDEX_NAME) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE()
           AND TABLE_NAME = 'sys_role' AND INDEX_NAME = 'uk_sys_role_code');
SET @ddl := IF(@c > 0, 'ALTER TABLE `sys_role` DROP INDEX `uk_sys_role_code`', 'DO 0');
PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;

-- ===================================================================
-- 3. sys_permission —— uk_sys_permission_code(perm_code) → uk_sys_permission_alive_code(alive_perm_code)
-- ===================================================================
SET @c := (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE()
           AND TABLE_NAME = 'sys_permission' AND COLUMN_NAME = 'delete_time');
SET @ddl := IF(@c = 0, 'ALTER TABLE `sys_permission` ADD COLUMN `delete_time` DATETIME(3) NULL DEFAULT NULL COMMENT ''逻辑删除时间：NULL=未删除''', 'DO 0');
PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;

UPDATE `sys_permission` SET `delete_time` = `update_time` WHERE `deleted` = 1 AND `delete_time` IS NULL;

SET @c := (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE()
           AND TABLE_NAME = 'sys_permission' AND COLUMN_NAME = 'alive_perm_code');
SET @ddl := IF(@c = 0, 'ALTER TABLE `sys_permission` ADD COLUMN `alive_perm_code` VARCHAR(64) GENERATED ALWAYS AS (IF(`deleted` = 0, `perm_code`, NULL)) STORED COMMENT ''存活行权限编码：已删除为 NULL，供唯一索引只约束存活行''', 'DO 0');
PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;

SET @c := (SELECT COUNT(DISTINCT INDEX_NAME) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE()
           AND TABLE_NAME = 'sys_permission' AND INDEX_NAME = 'uk_sys_permission_alive_code');
SET @ddl := IF(@c = 0, 'ALTER TABLE `sys_permission` ADD UNIQUE KEY `uk_sys_permission_alive_code` (`alive_perm_code`)', 'DO 0');
PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;

SET @c := (SELECT COUNT(DISTINCT INDEX_NAME) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE()
           AND TABLE_NAME = 'sys_permission' AND INDEX_NAME = 'uk_sys_permission_code');
SET @ddl := IF(@c > 0, 'ALTER TABLE `sys_permission` DROP INDEX `uk_sys_permission_code`', 'DO 0');
PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;

-- ===================================================================
-- 4. 结果自检：应看到 xxx_alive_xxx 唯一索引，且旧唯一索引已消失
-- ===================================================================
SELECT TABLE_NAME, INDEX_NAME, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) AS columns_in_index, NON_UNIQUE
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME IN ('sys_user', 'sys_role', 'sys_permission')
 GROUP BY TABLE_NAME, INDEX_NAME, NON_UNIQUE
 ORDER BY TABLE_NAME, INDEX_NAME;

-- ===================================================================
-- ROLLBACK（回滚脚本，按需执行；执行前请先物理清理"同名同编码"的重复历史行，
--           否则重建旧唯一索引会失败：旧索引不允许同名历史行共存）
-- ===================================================================
-- SET @ddl := 'ALTER TABLE `sys_user` DROP INDEX `uk_sys_user_alive_username`';          PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;
-- SET @ddl := 'ALTER TABLE `sys_user` ADD UNIQUE KEY `uk_sys_user_username` (`username`)'; PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;
-- SET @ddl := 'ALTER TABLE `sys_user` DROP COLUMN `alive_username`';                      PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;
-- SET @ddl := 'ALTER TABLE `sys_user` DROP COLUMN `delete_time`';                         PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;
--
-- SET @ddl := 'ALTER TABLE `sys_role` DROP INDEX `uk_sys_role_alive_code`';               PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;
-- SET @ddl := 'ALTER TABLE `sys_role` ADD UNIQUE KEY `uk_sys_role_code` (`role_code`)';   PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;
-- SET @ddl := 'ALTER TABLE `sys_role` DROP COLUMN `alive_role_code`';                     PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;
-- SET @ddl := 'ALTER TABLE `sys_role` DROP COLUMN `delete_time`';                         PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;
--
-- SET @ddl := 'ALTER TABLE `sys_permission` DROP INDEX `uk_sys_permission_alive_code`';                       PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;
-- SET @ddl := 'ALTER TABLE `sys_permission` ADD UNIQUE KEY `uk_sys_permission_code` (`perm_code`)';           PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;
-- SET @ddl := 'ALTER TABLE `sys_permission` DROP COLUMN `alive_perm_code`';                                   PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;
-- SET @ddl := 'ALTER TABLE `sys_permission` DROP COLUMN `delete_time`';                                       PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;
