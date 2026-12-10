-- ===================================================================
-- 31. 【P3-10】RAG 检索质量统计看板：权限码 + 索引自检（无建表、无 DDL）
--
-- 【背景】
--   P3-08 落库了检索历史（检索量、状态、召回分片），P3-09 落库了用户反馈（点赞/点踩），
--   但两者都只能"逐条查看"：运营想知道"整体检索质量如何、哪个知识库召回差、
--   失败率高不高"，只能人工翻列表。P3-10 增加**只读统计接口**把这两张表聚合成看板。
--
-- 【本脚本内容】
--   ① 权限码 rag:quality:view（幂等：NOT EXISTS 守护），
--      授权 ROLE_ADMIN(1) + ROLE_KB_MANAGER(2)；ROLE_KB_VIEWER(3) **不授权**（看板是运营/管理视角）。
--   ② 索引自检：确认统计所依赖的两个索引存在
--      —— kb_rag_query_history.idx_rag_history_user_time(user_id, create_time)
--      —— kb_rag_query_feedback.idx_history_id(query_history_id)
--   ③ 访问路径自检（EXPLAIN）：确认时间范围统计走 range/ref 而不是全表扫描。
--
-- 【明确不做的事】
--   * **不新增任何数据表**；
--   * **不 ALTER 任何现有表**（无建列、无删列、无索引变更）；
--   * 不改动 kb_rag_query_history / kb_rag_query_feedback 的任何写入逻辑。
--
-- 执行：mysql --default-character-set=utf8mb4 -h 127.0.0.1 -u <user> kb_db < db/31-rag-quality-permission.sql
-- ===================================================================

-- -------------------------------------------------------------------
-- ① 权限码（85）
-- -------------------------------------------------------------------
INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 85, 'rag:quality:view', '检索质量看板查看', 'API', 1, NULL, NULL, 16, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'rag:quality:view');

-- 授权：ROLE_ADMIN(1)
INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 99, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'rag:quality:view'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

-- 授权：ROLE_KB_MANAGER(2)（看板内部再按"可读知识库范围"下推数据权限）
INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 100, 2, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'rag:quality:view'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.role_id = 2 AND rp.permission_id = p.`id`);

-- -------------------------------------------------------------------
-- ② 索引自检（应看到：user_time 为 (user_id, create_time) 联合索引；history_id 为单列索引）
-- -------------------------------------------------------------------
SELECT TABLE_NAME, INDEX_NAME, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) AS columns_in_index,
       NON_UNIQUE, INDEX_TYPE
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = DATABASE()
   AND TABLE_NAME IN ('kb_rag_query_history', 'kb_rag_query_feedback')
   AND INDEX_NAME IN ('idx_rag_history_user_time', 'idx_rag_history_create_time', 'idx_history_id')
 GROUP BY TABLE_NAME, INDEX_NAME, NON_UNIQUE, INDEX_TYPE
 ORDER BY TABLE_NAME, INDEX_NAME;

-- -------------------------------------------------------------------
-- ③ 访问路径自检（EXPLAIN）
--    数据量小时优化器可能选择全表扫描（dev 只有几十行），但 possible_keys 必须包含上述索引，
--    说明时间范围统计有可用索引路径；生产数据量下会走 range/ref。
-- -------------------------------------------------------------------
EXPLAIN SELECT COUNT(1)
  FROM kb_rag_query_history
 WHERE create_time >= '2026-09-01 00:00:00' AND create_time <= '2026-10-14 23:59:59';

EXPLAIN SELECT user_id, COUNT(1)
  FROM kb_rag_query_history
 WHERE create_time >= '2026-09-01 00:00:00' AND create_time <= '2026-10-14 23:59:59'
 GROUP BY user_id;

EXPLAIN SELECT f.feedback_type, COUNT(1)
  FROM kb_rag_query_feedback f
  JOIN kb_rag_query_history h ON h.id = f.query_history_id
 WHERE h.create_time >= '2026-09-01 00:00:00' AND h.create_time <= '2026-10-14 23:59:59'
 GROUP BY f.feedback_type;

-- 权限自检：应看到 rag:quality:view 仅授予 1、2
SELECT p.`perm_code`, GROUP_CONCAT(rp.`role_id` ORDER BY rp.`role_id`) AS granted_role_ids
  FROM `sys_permission` p
  LEFT JOIN `sys_role_permission` rp ON rp.`permission_id` = p.`id`
 WHERE p.`perm_code` = 'rag:quality:view'
 GROUP BY p.`perm_code`;

-- ===================================================================
-- ROLLBACK（回滚脚本：按需执行）
-- 本脚本只插入权限数据，无表结构变更，回滚即删除权限与其授权关系。
-- ===================================================================
-- DELETE FROM `sys_role_permission` WHERE `permission_id` IN
--   (SELECT `id` FROM `sys_permission` WHERE `perm_code` = 'rag:quality:view');
-- DELETE FROM `sys_permission` WHERE `perm_code` = 'rag:quality:view';
