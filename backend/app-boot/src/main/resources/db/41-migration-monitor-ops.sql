-- ===================================================================
-- 【P5-05】迁移账本查询权限（monitor:migrate:view）
--
-- 【问题】
--   P5-04 实测过一次真实故障：迁移 39 因为子表 COLLATE 与父表不一致（ERROR 3780）
--   执行失败，应用直接起不来；而"哪个版本失败、报的什么错"只能连库翻
--   kb_schema_migration 才知道。运维手上没有 SQL 客户端时，排障会卡在第一步。
--   P5-05 提供 GET /api/monitor/migration/list 只读端点，把账本读成 JSON。
--
-- 【为什么单独开一个权限码】
--   账本里的 error_stack 可能包含库名、账号、SQL 片段，属于运维敏感信息：
--     · 复用 monitor:view 会让所有只读监控账号都能看到错误栈；
--     · 复用 monitor:script-metric 语义不对（那是"脚本写指标"）。
--   因此新增 104（101 死信运维、102 集合重建、103 脚本指标上报），仅授 ROLE_ADMIN。
--
-- 【为什么没有写权限】
--   删迁移记录 = 允许重放迁移，而 ALTER TABLE / CREATE INDEX / 权限 INSERT 都不保证幂等，
--   重放会把库改成"半新半旧"的状态。极端脏数据只允许运维连库手工清理，
--   这条边界写进 README 风险清单，不在接口层开口子。
--
-- 【约束】
--   只新增一行权限 + 一行授权，不改表结构、不动存量数据；幂等（NOT EXISTS 守护）。
--
-- 执行：mysql --default-character-set=utf8mb4 -h 127.0.0.1 -u <user> kb_db < db/41-migration-monitor-ops.sql
-- ===================================================================

-- -------------------------------------------------------------------
-- ① 权限码
-- -------------------------------------------------------------------
INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 104, 'monitor:migrate:view', '迁移账本查看', 'API', 1, NULL, NULL, 17, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'monitor:migrate:view');

-- -------------------------------------------------------------------
-- ② 仅管理员可查看（错误栈含运维敏感信息）
-- -------------------------------------------------------------------
INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 104, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'monitor:migrate:view'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

-- -------------------------------------------------------------------
-- ③ 自检
-- -------------------------------------------------------------------
SELECT p.`id`, p.`perm_code`,
       (SELECT COUNT(*) FROM `sys_role_permission` rp WHERE rp.`permission_id` = p.`id`) AS granted_roles
  FROM `sys_permission` p
 WHERE p.`perm_code` = 'monitor:migrate:view';
