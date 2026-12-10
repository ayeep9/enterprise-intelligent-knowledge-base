-- ===================================================================
-- 07. 文档秒传并发击穿修复：存活行内容 MD5 唯一（uk_kb_alive_file_md5）
--
-- 【问题本质：先查后插的竞态】
--   秒传原本是"应用层两步走"：
--     SELECT ... FROM kb_document WHERE kb_id = ? AND file_md5 = ? AND deleted = 0
--     查不到 → INSERT 新文档
--   并发上传同一个文件时，多个请求可以**同时通过第一步查询**，然后一起 INSERT，
--   于是产生多条 (kb_id, file_md5) 相同的存活文档 —— 秒传去重被击穿。
--   这是"检查-然后-动作"(check-then-act) 的经典竞态：应用层的判断没有原子性，
--   而分布式/多线程环境下必须由数据库提供原子性兜底。
--
-- 【方案：复用 STORED 生成列 —— 存活行内容唯一】
--   alive_file_md5 = IF(deleted = 0, file_md5, NULL)
--   UNIQUE KEY uk_kb_alive_file_md5 (kb_id, alive_file_md5)
--     * 存活行：alive_file_md5 = file_md5 → 同知识库同内容只能有一条存活文档（去重成立）；
--     * 已删除行：alive_file_md5 = NULL → MySQL 唯一索引不约束 NULL，
--       因此"删除后再次上传同一文件"不会被历史行阻塞（秒传可重新建立）。
--   与 05（知识库）/06（sys 三表）完全同构：唯一索引只约束"存活行"。
--
-- 【失败方如何处理】（见 DocumentService#insertDocumentDeduped）
--   并发落库的失败方拿到 1062 → 捕获后重查存活行（当前读 FOR UPDATE）→
--   返回已存在文档，保持秒传接口的返回结构与幂等语义，不向用户抛错。
--
-- 【幂等性】每步先查 information_schema 再执行：
--   * 存量库可重复执行；
--   * 全新建库（db/03-document.sql 已含新结构；kb_document 的建表脚本在本仓库是 03 而非 01）
--     上自动跳过，docker initdb 不报错。
--
-- 【增量迁移说明】
--   1) 本脚本只新增生成列与唯一索引，不改动任何既有列、不删除既有索引、不动数据；
--   2) 应用前先执行下面的"前置校验"：若返回结果非空，说明存量已存在同 (kb_id, file_md5)
--      的存活重复行（正是本缺陷产生的脏数据），必须先人工确认保留哪一条
--      （建议保留最早创建的一条，其余按业务确认后处理），否则 ADD UNIQUE KEY 会失败；
--   3) 本地库与栈库执行前置校验均为空（见 docs/p1/p1-08-instant-upload-race.md 实测记录）；
--   4) 存量环境需手动执行一次（docker-entrypoint-initdb.d 只在空库初始化时生效）。
--
-- 【回滚脚本】见文件末尾 ROLLBACK 段落。
-- ===================================================================

-- -------------------------------------------------------------------
-- 0) 前置校验：存量是否存在同 (kb_id, file_md5) 的存活重复行（应为空）
-- -------------------------------------------------------------------
SELECT kb_id, file_md5, COUNT(1) AS alive_cnt, MIN(create_time) AS first_time
  FROM `kb_document`
 WHERE `deleted` = 0
 GROUP BY kb_id, file_md5
HAVING COUNT(1) > 1;

-- -------------------------------------------------------------------
-- 1) 新增存活行内容生成列（已删除行为 NULL，从而不参与唯一约束）
-- -------------------------------------------------------------------
SET @col_exists := (SELECT COUNT(*) FROM information_schema.COLUMNS
                    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_document'
                      AND COLUMN_NAME = 'alive_file_md5');
SET @ddl := IF(@col_exists = 0,
    'ALTER TABLE `kb_document` ADD COLUMN `alive_file_md5` CHAR(32) GENERATED ALWAYS AS (IF(`deleted` = 0, `file_md5`, NULL)) STORED COMMENT ''存活行内容MD5：已删除为 NULL，供唯一索引只约束存活行''',
    'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- -------------------------------------------------------------------
-- 2) 新增联合唯一索引：同知识库 + 同内容 MD5，存活文档唯一
-- -------------------------------------------------------------------
SET @idx_exists := (SELECT COUNT(DISTINCT INDEX_NAME) FROM information_schema.STATISTICS
                    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_document'
                      AND INDEX_NAME = 'uk_kb_alive_file_md5');
SET @ddl := IF(@idx_exists = 0,
    'ALTER TABLE `kb_document` ADD UNIQUE KEY `uk_kb_alive_file_md5` (`kb_id`, `alive_file_md5`)',
    'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- -------------------------------------------------------------------
-- 3) 结果自检：应看到 uk_kb_alive_file_md5(kb_id, alive_file_md5)，NON_UNIQUE=0
-- -------------------------------------------------------------------
SELECT INDEX_NAME, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) AS columns_in_index, NON_UNIQUE
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_document'
 GROUP BY INDEX_NAME, NON_UNIQUE
 ORDER BY INDEX_NAME;

-- ===================================================================
-- ROLLBACK（回滚脚本：按需执行，执行后回到"仅应用层先查后插"的旧行为）
-- ===================================================================
-- SET @ddl := 'ALTER TABLE `kb_document` DROP INDEX `uk_kb_alive_file_md5`';
-- PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;
-- SET @ddl := 'ALTER TABLE `kb_document` DROP COLUMN `alive_file_md5`';
-- PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;
-- （回滚前请确认业务已能接受并发同文件上传可能产生多条存活文档）
