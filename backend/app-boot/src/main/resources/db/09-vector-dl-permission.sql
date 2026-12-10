-- ===================================================================
-- 09. 【P2-03】向量死信管理权限（仅管理员）
--
-- 【背景】
--   归档死信人工处理入口需要复用项目已有 RBAC：本项目的权限模型是
--   "权限码（sys_permission.perm_code）→ 角色（sys_role_permission）→ 用户"，
--   而 LoginUser 的 authorities 只由权限码构成（刻意不带 ROLE_ 前缀，见 LoginUser 注释），
--   因此"仅管理员可访问"必须落在权限码上：
--     vector:dl:list   查询死信（列表/详情）
--     vector:dl:retry  手动重试（单条/批量）
--   两个权限码都只授予 ROLE_ADMIN（role_id = 1），不授予 KB_MANAGER / KB_VIEWER。
--
-- 【幂等性】用 NOT EXISTS 守护：存量库可重复执行，全新建库（02-init-data.sql 已含同样数据）自动跳过。
--
-- 【回滚】
--   DELETE FROM sys_role_permission WHERE permission_id IN
--     (SELECT id FROM sys_permission WHERE perm_code IN ('vector:dl:list','vector:dl:retry'));
--   DELETE FROM sys_permission WHERE perm_code IN ('vector:dl:list','vector:dl:retry');
--
-- 【注意】本脚本不涉及 kb_vector_delete_dl 表结构，也不改动任何业务代码。
-- ===================================================================

-- 1) 权限码：查询（顶级权限，parent_id = 0）
INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 50, 'vector:dl:list', '向量死信查询', 'API', 0, NULL, NULL, 1, 1
 WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'vector:dl:list');

-- 2) 权限码：手动重试
INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 51, 'vector:dl:retry', '向量死信手动重试', 'API', 0, NULL, NULL, 2, 1
 WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'vector:dl:retry');

-- 3) 授予 ROLE_ADMIN（role_id = 1）：查询权限
INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 50, 1, p.`id` FROM `sys_permission` p
 WHERE p.`perm_code` = 'vector:dl:list'
   AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp
                    WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

-- 4) 授予 ROLE_ADMIN（role_id = 1）：重试权限
INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 51, 1, p.`id` FROM `sys_permission` p
 WHERE p.`perm_code` = 'vector:dl:retry'
   AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp
                    WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

-- 5) 自检：应看到两条权限均只授予 role_id = 1
SELECT p.`perm_code`, rp.`role_id`
  FROM `sys_permission` p
  LEFT JOIN `sys_role_permission` rp ON rp.`permission_id` = p.`id`
 WHERE p.`perm_code` IN ('vector:dl:list', 'vector:dl:retry')
 ORDER BY p.`perm_code`, rp.`role_id`;
