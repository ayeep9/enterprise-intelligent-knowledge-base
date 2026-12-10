-- ===================================================================
-- 18. 【P2-18】监控看板权限（仅管理员）
--
-- 【背景】
--   监控看板暴露全系统的业务指标与组件连通性（知识库规模、解析成功率、死信积压、
--   审计异常量、依赖健康度），属于"运维视角"的敏感信息，只应给管理员看。
--   本项目权限模型是"权限码（sys_permission.perm_code）→ 角色（sys_role_permission）→ 用户"，
--   LoginUser 的 authorities 只由权限码构成（刻意不带 ROLE_ 前缀），因此"仅管理员"
--   必须落在权限码上：
--     monitor:view   监控看板查询（总览 / 解析统计 / 死信统计 / 健康探测）
--
-- 【范围说明】
--   本脚本【不新增任何数据库表】，只插入一条权限码并授予 ROLE_ADMIN（role_id = 1）；
--   P2-18 的统计全部是对既有业务表的只读聚合查询。
--
-- 【幂等性】用 NOT EXISTS 守护：存量库可重复执行，全新建库（02-init-data.sql 已含同样数据）自动跳过。
--
-- 【回滚】
--   DELETE FROM sys_role_permission WHERE permission_id IN
--     (SELECT id FROM sys_permission WHERE perm_code = 'monitor:view');
--   DELETE FROM sys_permission WHERE perm_code = 'monitor:view';
--
-- 执行：mysql --default-character-set=utf8mb4 -h 127.0.0.1 -u <user> kb_db < db/18-monitor-permission.sql
-- ===================================================================

-- 1) 权限码：监控看板查询（id = 70，紧随 P2-16 的 66~69）
INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 70, 'monitor:view', '监控看板查询', 'API', 0, NULL, NULL, 17, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'monitor:view');

-- 2) 授予 ROLE_ADMIN（role_id = 1）
INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 70, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'monitor:view'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp
                   WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

-- 3) 自检：应看到一条权限，且只授予 role_id = 1
SELECT p.`perm_code`, p.`perm_name`, rp.`role_id`
  FROM `sys_permission` p
  LEFT JOIN `sys_role_permission` rp ON rp.`permission_id` = p.`id`
 WHERE p.`perm_code` = 'monitor:view';
