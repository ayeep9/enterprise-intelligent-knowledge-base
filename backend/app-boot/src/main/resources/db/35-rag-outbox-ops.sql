-- ===================================================================
-- 【P4-04】检索历史死信运维权限（outbox replay / discard）
--
-- 【问题】
--   P4-03 引入 kb_rag_history_outbox 后，落库连续失败的消息会被标记为 DEAD 并停止自动重试。
--   处置方式当时只有"直接连库改状态"：既没有审计，也容易被误操作（把 PENDING 改成 DEAD、
--   或把已成功的历史重复写入）。
--
-- 【本脚本内容】
--   ① 权限码 rag:outbox:operate（幂等：NOT EXISTS 守护）
--   ② 仅授予 ROLE_ADMIN(1)：死信重放会重复写入检索历史，属于运维动作，不对业务角色开放
--   ③ 自检 SELECT
--
-- 【约束】
--   只新增一行权限 + 一行授权，不改表结构、不改任何存量数据。
--   状态机约束（只允许 DEAD → PENDING / DISCARDED）由服务层与 UPDATE ... WHERE status='DEAD'
--   双重保证，不依赖本脚本。
--
-- 执行：mysql --default-character-set=utf8mb4 -h 127.0.0.1 -u <user> kb_db < db/35-rag-outbox-ops.sql
-- ===================================================================

-- -------------------------------------------------------------------
-- ① 权限码（101：沿用 sys_permission 既有自增区段，81/82 已被检索历史占用）
-- -------------------------------------------------------------------
INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 101, 'rag:outbox:operate', '检索历史死信运维', 'API', 1, NULL, NULL, 14, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'rag:outbox:operate');

-- -------------------------------------------------------------------
-- ② 仅管理员可重放/丢弃死信
-- -------------------------------------------------------------------
INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 101, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'rag:outbox:operate'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

-- -------------------------------------------------------------------
-- ③ 自检
-- -------------------------------------------------------------------
SELECT p.`id` AS permission_id, p.`perm_code`, COUNT(rp.`id`) AS granted_roles
  FROM `sys_permission` p
  LEFT JOIN `sys_role_permission` rp ON rp.`permission_id` = p.`id`
 WHERE p.`perm_code` = 'rag:outbox:operate'
 GROUP BY p.`id`, p.`perm_code`;

SELECT status, COUNT(1) AS rows_cnt FROM `kb_rag_history_outbox` GROUP BY status;

-- -------------------------------------------------------------------
-- 回滚说明
--   若需撤销本脚本：
--     DELETE FROM `sys_role_permission` WHERE `permission_id` = 101;
--     DELETE FROM `sys_permission` WHERE `perm_code` = 'rag:outbox:operate';
-- -------------------------------------------------------------------
