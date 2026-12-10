-- 【P2-13】文档回收站：权限码迁移（存量库，幂等）
--
-- 作用：新增三个权限码并仅授予 ROLE_ADMIN（role_id = 1）：
--   doc:recycle:list    文档回收站查看（列表/详情/批量任务进度）
--   doc:recycle:restore 文档回收站恢复（单条/批量）
--   doc:recycle:remove  文档回收站永久物理删除（批量，不可逆）
-- 特性：幂等（存在性判断）；文件末尾附回滚语句。
--
-- 执行：mysql --default-character-set=utf8mb4 -h 127.0.0.1 -u <user> kb_db < db/15-doc-recycle.sql

INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 59, 'doc:recycle:list', '文档回收站查看', 'API', 0, NULL, NULL, 8, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'doc:recycle:list');

INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 60, 'doc:recycle:restore', '文档回收站恢复', 'API', 0, NULL, NULL, 9, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'doc:recycle:restore');

INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 61, 'doc:recycle:remove', '文档回收站永久删除', 'API', 0, NULL, NULL, 10, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'doc:recycle:remove');

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 59, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'doc:recycle:list'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 60, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'doc:recycle:restore'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 61, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'doc:recycle:remove'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

-- 自检
SELECT p.`perm_code` AS perm_code,
       GROUP_CONCAT(rp.`role_id` ORDER BY rp.`role_id`) AS granted_role_ids
FROM `sys_permission` p
LEFT JOIN `sys_role_permission` rp ON rp.`permission_id` = p.`id`
WHERE p.`perm_code` LIKE 'doc:recycle:%'
GROUP BY p.`perm_code`
ORDER BY p.`perm_code`;

-- 回滚（如需撤销，取消注释执行）：
-- DELETE FROM `sys_role_permission` WHERE `permission_id` IN (SELECT `id` FROM `sys_permission` WHERE `perm_code` LIKE 'doc:recycle:%');
-- DELETE FROM `sys_permission` WHERE `perm_code` LIKE 'doc:recycle:%';
