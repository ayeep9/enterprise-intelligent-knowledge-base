-- 【P2-12】知识库回收站：权限码迁移（存量库，幂等）
--
-- 作用：新增三个权限码并仅授予 ROLE_ADMIN（role_id = 1）：
--   kb:recycle:list    回收站查看（列表/详情/批量任务进度）
--   kb:recycle:restore 回收站恢复（单条/批量）
--   kb:recycle:remove  回收站永久物理删除（批量，不可逆）
-- 特性：幂等（存在性判断）；文件末尾附回滚语句。
--
-- 执行：mysql --default-character-set=utf8mb4 -h 127.0.0.1 -u <user> kb_db < db/14-kb-recycle.sql

INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 56, 'kb:recycle:list', '知识库回收站查看', 'API', 0, NULL, NULL, 5, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'kb:recycle:list');

INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 57, 'kb:recycle:restore', '知识库回收站恢复', 'API', 0, NULL, NULL, 6, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'kb:recycle:restore');

INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 58, 'kb:recycle:remove', '知识库回收站永久删除', 'API', 0, NULL, NULL, 7, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'kb:recycle:remove');

-- 仅授予 ROLE_ADMIN
INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 56, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'kb:recycle:list'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 57, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'kb:recycle:restore'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 58, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'kb:recycle:remove'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

-- 自检
SELECT p.`perm_code` AS perm_code,
       GROUP_CONCAT(rp.`role_id` ORDER BY rp.`role_id`) AS granted_role_ids
FROM `sys_permission` p
LEFT JOIN `sys_role_permission` rp ON rp.`permission_id` = p.`id`
WHERE p.`perm_code` LIKE 'kb:recycle:%'
GROUP BY p.`perm_code`
ORDER BY p.`perm_code`;

-- 回滚（如需撤销，取消注释执行）：
-- DELETE FROM `sys_role_permission` WHERE `permission_id` IN (SELECT `id` FROM `sys_permission` WHERE `perm_code` LIKE 'kb:recycle:%');
-- DELETE FROM `sys_permission` WHERE `perm_code` LIKE 'kb:recycle:%';
