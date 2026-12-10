-- 【P2-10】死信批量操作：权限码迁移（存量库，幂等）
--
-- 作用：新增权限码 vector:dl:batch（死信批量归档 / 批量物理删除），仅授予 ROLE_ADMIN（role_id = 1）。
--       批量重试沿用 P2-03 的 vector:dl:retry；列表/详情/任务状态沿用 vector:dl:list。
-- 特性：幂等（存在性判断）；文件末尾附回滚语句。
--
-- 执行：mysql --default-character-set=utf8mb4 -h 127.0.0.1 -u <user> kb_db < db/12-vector-dl-batch-permission.sql

-- 1) 权限码：死信批量操作（顶级权限，parent_id = 0）
INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 54, 'vector:dl:batch', '向量死信批量操作', 'API', 0, NULL, NULL, 3, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'vector:dl:batch');

-- 2) 仅授予 ROLE_ADMIN（role_id = 1）
INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 54, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'vector:dl:batch'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp
                  WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

-- 3) 自检：三个死信相关权限码及其授予角色
SELECT p.`perm_code` AS perm_code,
       GROUP_CONCAT(rp.`role_id` ORDER BY rp.`role_id`) AS granted_role_ids
FROM `sys_permission` p
LEFT JOIN `sys_role_permission` rp ON rp.`permission_id` = p.`id`
WHERE p.`perm_code` IN ('vector:dl:list', 'vector:dl:retry', 'vector:dl:batch')
GROUP BY p.`perm_code`
ORDER BY p.`perm_code`;

-- 回滚（如需撤销，取消注释执行）：
-- DELETE FROM `sys_role_permission` WHERE `permission_id` = (SELECT `id` FROM `sys_permission` WHERE `perm_code` = 'vector:dl:batch');
-- DELETE FROM `sys_permission` WHERE `perm_code` = 'vector:dl:batch';
