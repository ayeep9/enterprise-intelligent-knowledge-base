-- ===================================================================
-- 【P5-03】脚本指标上报权限（monitor:script-metric）
--
-- 【问题】
--   P5-02 的 scripts/cache-legacy-purge.sh 只能在本地打印"删了多少 key"，
--   运维动作进不了 Grafana：谁在什么时候清了哪个前缀、清成功没有，全靠翻终端。
--   P5-03 让脚本把动作 POST 给后端的内置指标接收端点。
--
-- 【为什么单独开一个权限码】
--   接收端点的作用是"写指标"，不是"读监控"：
--     · 复用 monitor:view 会让所有只读监控账号都能写指标（越权）；
--     · 复用 rag:vector:rebuild 语义又完全不对（清理缓存 ≠ 重建集合）。
--   因此新增 103（101 属 P4-04 死信运维、102 属 P5-02 集合重建），仅授 ROLE_ADMIN。
--
-- 【约束】
--   只新增一行权限 + 一行授权，不改表结构、不动存量数据；幂等（NOT EXISTS 守护）。
--
-- 执行：mysql --default-character-set=utf8mb4 -h 127.0.0.1 -u <user> kb_db < db/38-script-metric-ops.sql
-- ===================================================================

-- -------------------------------------------------------------------
-- ① 权限码
-- -------------------------------------------------------------------
INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 103, 'monitor:script-metric', '脚本指标上报', 'API', 1, NULL, NULL, 16, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'monitor:script-metric');

-- -------------------------------------------------------------------
-- ② 仅管理员可上报（脚本以管理员令牌运行）
-- -------------------------------------------------------------------
INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 103, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'monitor:script-metric'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

-- -------------------------------------------------------------------
-- ③ 自检
-- -------------------------------------------------------------------
SELECT p.`id`, p.`perm_code`,
       (SELECT COUNT(*) FROM `sys_role_permission` rp WHERE rp.`permission_id` = p.`id`) AS granted_roles
  FROM `sys_permission` p
 WHERE p.`perm_code` = 'monitor:script-metric';
