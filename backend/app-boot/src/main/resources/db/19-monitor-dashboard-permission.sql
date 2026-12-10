-- ===================================================================
-- 19. 【P2-19】监控看板前端页面权限（仅管理员）
--
-- 【背景】
--   P2-19 新增前端页面「监控中心 → 全链路指标看板」。
--   页面本身需要一条**菜单/页面级**权限码来决定"菜单是否可见、路由是否放行"；
--   页面内调用的 P2-18 指标接口另有 API 级权限码 monitor:view（db/18 已建）。
--   本项目的权限模型是"权限码（sys_permission.perm_code）→ 角色（sys_role_permission）→ 用户"，
--   LoginUser 的 authorities 只由权限码构成（刻意不带 ROLE_ 前缀），因此"仅管理员"
--   必须落在权限码上：
--     monitor:dashboard:view   全链路指标看板（菜单 + 页面路由）
--
-- 【范围说明】
--   本脚本【不新增任何数据库表】，只插入一条菜单权限码并授予 ROLE_ADMIN（role_id = 1）；
--   P2-19 只新增前端页面代码，不改动任何后端代码。
--
-- 【幂等性】用 NOT EXISTS 守护：存量库可重复执行，全新建库（02-init-data.sql 已含同样数据）自动跳过。
--
-- 【回滚】
--   DELETE FROM sys_role_permission WHERE permission_id IN
--     (SELECT id FROM sys_permission WHERE perm_code = 'monitor:dashboard:view');
--   DELETE FROM sys_permission WHERE perm_code = 'monitor:dashboard:view';
--
-- 执行：mysql --default-character-set=utf8mb4 -h 127.0.0.1 -u <user> kb_db < db/19-monitor-dashboard-permission.sql
-- ===================================================================

-- 1) 菜单权限码：监控中心 → 全链路指标看板（id = 71，紧随 P2-18 的 70）
INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 71, 'monitor:dashboard:view', '全链路指标看板', 'MENU', 0, '/monitor/dashboard', 'Monitor', 18, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'monitor:dashboard:view');

-- 2) 授予 ROLE_ADMIN（role_id = 1）
INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 71, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'monitor:dashboard:view'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp
                   WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

-- 3) 自检：应看到一条菜单权限，且只授予 role_id = 1
SELECT p.`perm_code`, p.`perm_name`, p.`type`, p.`path`, rp.`role_id`
  FROM `sys_permission` p
  LEFT JOIN `sys_role_permission` rp ON rp.`permission_id` = p.`id`
 WHERE p.`perm_code` = 'monitor:dashboard:view';
