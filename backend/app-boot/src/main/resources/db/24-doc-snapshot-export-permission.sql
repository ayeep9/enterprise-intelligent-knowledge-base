-- ===================================================================
-- 24. 【P2-24】文档快照导出权限：doc:snapshot:export
--
-- 【背景】
--   P2-21~P2-23 完成了快照的存储、清理与知识库级策略。P2-24 增加"导出"能力
--   （单快照 markdown / 单文档全部版本 zip），用于归档、离线审计与数据备份。
--   导出属于"数据外带"，与"查看历史"不是一回事，因此单独一个权限码，便于按角色收口。
--
-- 【范围】本脚本只新增 1 条权限码 + 授权：
--   * 无建表、无字段、无数据变更（快照表结构复用 kb_doc_snapshot）；
--   * 不涉及任何索引调整。
--
-- 【授权范围】ROLE_ADMIN(1) + ROLE_KB_MANAGER(2)：
--   与既有的 doc:snapshot:list / doc:snapshot:restore 保持一致——能看能回滚的角色也应该能导出。
--   （导出仍是只读操作，且每次都会写 SNAPSHOT_EXPORT 审计，可追溯。）
--
-- 【幂等性】NOT EXISTS 守护，可重复执行（与 db/15、db/21、db/22 同一范式）。
--
-- 【回滚】见文件末尾 ROLLBACK 段落。
--
-- 执行：mysql --default-character-set=utf8mb4 -h 127.0.0.1 -u <user> kb_db < db/24-doc-snapshot-export-permission.sql
-- ===================================================================

INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 76, 'doc:snapshot:export', '文档快照导出', 'API', 3, NULL, NULL, 9, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'doc:snapshot:export');

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 79, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'doc:snapshot:export'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 80, 2, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'doc:snapshot:export'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.role_id = 2 AND rp.`permission_id` = p.`id`);

-- 自检：应看到 doc:snapshot:export 仅授予 1、2
SELECT p.`perm_code` AS perm_code,
       GROUP_CONCAT(rp.`role_id` ORDER BY rp.`role_id`) AS granted_role_ids
  FROM `sys_permission` p
  LEFT JOIN `sys_role_permission` rp ON rp.`permission_id` = p.`id`
 WHERE p.`perm_code` = 'doc:snapshot:export'
 GROUP BY p.`perm_code`;

-- ===================================================================
-- ROLLBACK（回滚脚本：按需执行）
-- ===================================================================
-- DELETE FROM `sys_role_permission` WHERE `permission_id` IN
--   (SELECT `id` FROM `sys_permission` WHERE `perm_code` = 'doc:snapshot:export');
-- DELETE FROM `sys_permission` WHERE `perm_code` = 'doc:snapshot:export';
