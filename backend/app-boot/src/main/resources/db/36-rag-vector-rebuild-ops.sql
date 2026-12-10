-- ===================================================================
-- 【P5-02】向量集合重建运维权限（rebuild-collection）
--
-- 【问题】
--   P5-01 的维度探测能在启动期发现"模型维度 ≠ 集合维度"，但修复手段只有
--   "改配置 + 手工删集合 + 手工重向量化"。手工操作既没有审计留痕，
--   也容易在删集合后忘记重建索引，导致检索静默失败。
--
-- 【本脚本内容】
--   ① 权限码 rag:vector:rebuild（幂等：NOT EXISTS 守护）
--   ② 仅授予 ROLE_ADMIN(1)：删集合 + 全量重向量化是破坏性运维动作，
--      不对 KB_MANAGER / KB_VIEWER 开放
--   ③ 自检 SELECT
--
-- 【约束】
--   只新增一行权限 + 一行授权，不改表结构、不改任何存量数据。
--   真正的安全边界在服务层：开关默认关闭（app.rag.model.collection-rebuild.enabled=false）、
--   必须 confirm=true、目标维度必须与当前模型维度一致，三者缺一不执行。
--
-- 执行：mysql --default-character-set=utf8mb4 -h 127.0.0.1 -u <user> kb_db < db/36-rag-vector-rebuild-ops.sql
-- ===================================================================

-- -------------------------------------------------------------------
-- ① 权限码（102：101 已被 P4-04 的 rag:outbox:operate 占用）
-- -------------------------------------------------------------------
INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 102, 'rag:vector:rebuild', '向量集合重建运维', 'API', 1, NULL, NULL, 15, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'rag:vector:rebuild');

-- -------------------------------------------------------------------
-- ② 仅管理员可重建集合
-- -------------------------------------------------------------------
INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 102, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'rag:vector:rebuild'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

-- -------------------------------------------------------------------
-- ③ 自检
-- -------------------------------------------------------------------
SELECT p.`id` AS permission_id, p.`perm_code`, COUNT(rp.`id`) AS granted_roles
  FROM `sys_permission` p
  LEFT JOIN `sys_role_permission` rp ON rp.`permission_id` = p.`id`
 WHERE p.`perm_code` = 'rag:vector:rebuild'
 GROUP BY p.`id`, p.`perm_code`;

-- -------------------------------------------------------------------
-- 回滚说明
--   若需撤销本脚本：
--     DELETE FROM `sys_role_permission` WHERE `permission_id` = 102;
--     DELETE FROM `sys_permission` WHERE `perm_code` = 'rag:vector:rebuild';
-- -------------------------------------------------------------------
