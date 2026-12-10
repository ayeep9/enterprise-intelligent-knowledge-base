-- 【P2-08】知识库计数重算修复功能：权限码迁移（存量库）
--
-- 作用：新增权限码 kb:count:recalc（知识库计数修复），并仅授予 ROLE_ADMIN（role_id = 1）。
-- 特性：幂等——重复执行不会重复插入（以 perm_code / role_id+permission_id 存在性判断）；
--       可回滚——文件末尾附回滚语句（默认注释）。
-- 说明：本项目权限模型中 LoginUser 的 authorities 只由权限码构成（不带 ROLE_ 前缀），
--       因此"仅管理员"通过"权限码只授予管理员角色"来表达，而不是 hasRole。
--
-- 执行：mysql -h 127.0.0.1 -u <user> kb_db < db/10-kb-count-recalc-permission.sql

-- 1) 权限码：知识库计数修复（顶级权限，parent_id = 0）
INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 52, 'kb:count:recalc', '知识库计数修复', 'API', 0, NULL, NULL, 3, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'kb:count:recalc');

-- 2) 仅授予 ROLE_ADMIN（role_id = 1）
INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 52, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'kb:count:recalc'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp
                  WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

-- 3) 自检：确认权限已存在且只授予管理员
SELECT p.`perm_code` AS perm_code,
       GROUP_CONCAT(rp.`role_id` ORDER BY rp.`role_id`) AS granted_role_ids
FROM `sys_permission` p
LEFT JOIN `sys_role_permission` rp ON rp.`permission_id` = p.`id`
WHERE p.`perm_code` = 'kb:count:recalc'
GROUP BY p.`perm_code`;

-- 回滚（如需撤销，取消注释执行）：
-- DELETE FROM `sys_role_permission` WHERE `permission_id` = (SELECT `id` FROM `sys_permission` WHERE `perm_code` = 'kb:count:recalc');
-- DELETE FROM `sys_permission` WHERE `perm_code` = 'kb:count:recalc';
