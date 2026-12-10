-- ===================================================================
-- 22. 【P2-22】文档快照清理：create_time 索引 + 清理权限码
--
-- 【背景】
--   P2-21 建立了文档历史版本快照，但每次"文档更新 + 回滚"都会追加一条完整正文，
--   高频编辑长文档会让 kb_doc_snapshot 持续膨胀。P2-22 增加"按保留时长 + 单文档数量上限"
--   的自动清理与管理员手动清理入口；清理按 create_time 找过期行，因此需要该列索引。
--
-- 【范围】本脚本只新增一个索引 + 一个权限码：
--   * 不新增表、不改列、不动数据；
--   * 清理只物理删除 kb_doc_snapshot 行，不触碰 kb_document / kb_chunk / Milvus / MinIO。
--
-- 【幂等性】先查 information_schema 再执行（与 db/05、db/07、db/20 同一范式）；
--   权限插入用 NOT EXISTS 守护。存量库可重复执行，全新建库自动跳过。
--
-- 【回滚】见文件末尾 ROLLBACK 段落。
--
-- 执行：mysql --default-character-set=utf8mb4 -h 127.0.0.1 -u <user> kb_db < db/22-doc-snapshot-clean.sql
-- ===================================================================

-- -------------------------------------------------------------------
-- 1) 过期清理索引：create_time（清理任务按"创建时间早于 N 天前"筛选）
-- -------------------------------------------------------------------
SET @idx_exists := (SELECT COUNT(DISTINCT INDEX_NAME) FROM information_schema.STATISTICS
                    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_doc_snapshot'
                      AND INDEX_NAME = 'idx_snapshot_create_time');
SET @ddl := IF(@idx_exists = 0,
    'ALTER TABLE `kb_doc_snapshot` ADD KEY `idx_snapshot_create_time` (`create_time`)',
    'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- -------------------------------------------------------------------
-- 2) 权限码：doc:snapshot:clean（手动清理入口，仅授予 ROLE_ADMIN）
--    为什么只给管理员：手动清理是**全局运维动作**（会扫描所有文档的快照），
--    与按知识库授权的业务权限性质不同，因此不随 ROLE_KB_MANAGER 下发。
-- -------------------------------------------------------------------
INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 75, 'doc:snapshot:clean', '文档快照清理', 'API', 3, NULL, NULL, 8, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'doc:snapshot:clean');

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 78, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'doc:snapshot:clean'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

-- -------------------------------------------------------------------
-- 3) 自检：索引 + 权限授权
-- -------------------------------------------------------------------
SELECT INDEX_NAME, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) AS columns_in_index, NON_UNIQUE
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_doc_snapshot'
 GROUP BY INDEX_NAME, NON_UNIQUE
 ORDER BY INDEX_NAME;

SELECT p.`perm_code` AS perm_code,
       GROUP_CONCAT(rp.`role_id` ORDER BY rp.`role_id`) AS granted_role_ids
  FROM `sys_permission` p
  LEFT JOIN `sys_role_permission` rp ON rp.`permission_id` = p.`id`
 WHERE p.`perm_code` = 'doc:snapshot:clean'
 GROUP BY p.`perm_code`;

-- ===================================================================
-- ROLLBACK（回滚脚本：按需执行）
-- ===================================================================
-- DELETE FROM `sys_role_permission` WHERE `permission_id` IN
--   (SELECT `id` FROM `sys_permission` WHERE `perm_code` = 'doc:snapshot:clean');
-- DELETE FROM `sys_permission` WHERE `perm_code` = 'doc:snapshot:clean';
-- SET @ddl := 'ALTER TABLE `kb_doc_snapshot` DROP INDEX `idx_snapshot_create_time`';
-- PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;
