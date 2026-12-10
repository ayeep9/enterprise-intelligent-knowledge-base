-- ===================================================================
-- 29. 【P3-08】RAG 检索历史持久化：kb_rag_query_history + 权限码
--
-- 【背景】
--   P3-01~P3-07 把检索链路做成了"可观测 + 可缓存 + 可熔断 + 可并行"，
--   但**用户自己的检索记录没有任何持久化**：进程内滚动窗口只有 5 分钟，
--   Prometheus 指标是聚合值，用户想回看"我上周搜过什么、召回了哪些分片"无从查起。
--   P3-08 增加单张历史表：只记录**检索请求与召回分片信息**，
--   **不存储大模型回答内容**（表内不存在任何答案/正文字段，从结构上杜绝）。
--
-- 【本脚本内容】
--   ① 建表 kb_rag_query_history（幂等：CREATE TABLE IF NOT EXISTS）
--   ② 索引补齐：user_id 索引、create_time 索引、(user_id, create_time) 联合索引
--      （幂等：逐索引查 information_schema，老库缺索引自动补）
--   ③ 权限码 rag:history:list / rag:history:remove（幂等：NOT EXISTS 守护）
--   ④ 授权：ROLE_ADMIN(1) + ROLE_KB_MANAGER(2) + ROLE_KB_VIEWER(3)
--      —— 每个登录用户都要能看/删**自己的**记录，因此三个角色都要授权；
--         "看全部用户"由服务层按 ROLE_ADMIN 判定，与权限码无关。
--   ⑤ 自检 SELECT + 回滚说明
--
-- 【约束】只新增这一张业务表，**不改动任何现有表结构**（无 ALTER 现有表、无删列、无删数据）。
--
-- 【与 02-init-data.sql 的关系】本脚本独立幂等，可单独执行；全新库按 01→29 顺序执行即可。
--
-- 执行：mysql --default-character-set=utf8mb4 -h 127.0.0.1 -u <user> kb_db < db/29-rag-query-history.sql
-- ===================================================================

-- -------------------------------------------------------------------
-- ① 检索历史表
--   注意：没有任何"答案/回答/正文"列 —— 需求要求严禁存储大模型回答内容
-- -------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `kb_rag_query_history` (
  `id`            BIGINT        NOT NULL                 COMMENT '主键（雪花ID）',
  `user_id`       BIGINT        NOT NULL                 COMMENT '检索发起人用户ID（数据权限依据）',
  `kb_ids`        VARCHAR(500)  DEFAULT NULL             COMMENT '本次检索的知识库ID列表（JSON 数组，如 [1,2]）',
  `query_text`    VARCHAR(1000) NOT NULL                 COMMENT '检索 query（超长截断；仅检索请求，不含大模型回答）',
  `top_k`         INT           DEFAULT NULL             COMMENT '检索入参 topK',
  `min_score`     DECIMAL(8,6)  DEFAULT NULL             COMMENT '检索入参 minScore（可空=未指定）',
  `search_mode`   VARCHAR(16)   NOT NULL DEFAULT 'single' COMMENT '检索模式：single=单库 / parallel=多库并行',
  `elapsed_ms`    BIGINT        NOT NULL DEFAULT 0       COMMENT '检索耗时（毫秒）',
  `status`        VARCHAR(16)   NOT NULL DEFAULT 'success' COMMENT '检索状态：success/partial_fail/fail',
  `chunk_count`   INT           NOT NULL DEFAULT 0       COMMENT '召回分片数量（进入上下文的分片数）',
  `chunk_summary` VARCHAR(2000) DEFAULT NULL             COMMENT '召回分片摘要（chunkId/docId/kbId/score，超长截断；不含正文）',
  `create_time`   DATETIME      NOT NULL                 COMMENT '创建时间（检索完成时间）',
  PRIMARY KEY (`id`),
  KEY `idx_rag_history_user` (`user_id`),
  KEY `idx_rag_history_create_time` (`create_time`),
  KEY `idx_rag_history_user_time` (`user_id`, `create_time`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '【P3-08】RAG 检索历史（只记检索请求与召回分片，不含大模型回答）';

-- -------------------------------------------------------------------
-- ② 索引补齐（表已存在但缺索引时逐条补；已存在则跳过）
-- -------------------------------------------------------------------
SET @db := DATABASE();

SET @sql := (SELECT IF(COUNT(1) = 0,
    'ALTER TABLE `kb_rag_query_history` ADD KEY `idx_rag_history_user` (`user_id`)', 'SELECT 1')
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'kb_rag_query_history' AND INDEX_NAME = 'idx_rag_history_user');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql := (SELECT IF(COUNT(1) = 0,
    'ALTER TABLE `kb_rag_query_history` ADD KEY `idx_rag_history_create_time` (`create_time`)', 'SELECT 1')
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'kb_rag_query_history' AND INDEX_NAME = 'idx_rag_history_create_time');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 联合索引：分页查询固定按 user_id 过滤 + create_time 倒序，联合索引可避免回表排序
SET @sql := (SELECT IF(COUNT(1) = 0,
    'ALTER TABLE `kb_rag_query_history` ADD KEY `idx_rag_history_user_time` (`user_id`, `create_time`)', 'SELECT 1')
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'kb_rag_query_history' AND INDEX_NAME = 'idx_rag_history_user_time');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- -------------------------------------------------------------------
-- ③ 权限码（81 list / 82 remove）
--    parent_id = 1（与既有 API 权限同一父节点）
-- -------------------------------------------------------------------
INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 81, 'rag:history:list', '检索历史查看', 'API', 1, NULL, NULL, 12, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'rag:history:list');

INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 82, 'rag:history:remove', '检索历史删除', 'API', 1, NULL, NULL, 13, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'rag:history:remove');

-- -------------------------------------------------------------------
-- ④ 授权：三个角色都授予（每人只管自己的记录；"看全部"由 ROLE_ADMIN 在服务层判定）
-- -------------------------------------------------------------------
INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 89, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'rag:history:list'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 90, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'rag:history:remove'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.role_id = 1 AND rp.permission_id = p.`id`);

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 91, 2, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'rag:history:list'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.role_id = 2 AND rp.permission_id = p.`id`);

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 92, 2, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'rag:history:remove'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.role_id = 2 AND rp.permission_id = p.`id`);

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 93, 3, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'rag:history:list'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.role_id = 3 AND rp.permission_id = p.`id`);

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 94, 3, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'rag:history:remove'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.role_id = 3 AND rp.permission_id = p.`id`);

-- -------------------------------------------------------------------
-- ⑤ 自检
-- -------------------------------------------------------------------
SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT, COLUMN_COMMENT
  FROM information_schema.COLUMNS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_rag_query_history'
 ORDER BY ORDINAL_POSITION;

SELECT INDEX_NAME, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) AS columns_in_index, NON_UNIQUE
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_rag_query_history'
 GROUP BY INDEX_NAME, NON_UNIQUE
 ORDER BY INDEX_NAME;

-- 应看到 rag:history:list / rag:history:remove 分别授予 1、2、3
SELECT p.`perm_code`, GROUP_CONCAT(rp.`role_id` ORDER BY rp.`role_id`) AS granted_role_ids
  FROM `sys_permission` p
  LEFT JOIN `sys_role_permission` rp ON rp.`permission_id` = p.`id`
 WHERE p.`perm_code` IN ('rag:history:list', 'rag:history:remove')
 GROUP BY p.`perm_code`;

-- ===================================================================
-- ROLLBACK（回滚脚本：按需执行）
-- ===================================================================
-- DELETE FROM `sys_role_permission` WHERE `permission_id` IN
--   (SELECT `id` FROM `sys_permission` WHERE `perm_code` IN ('rag:history:list', 'rag:history:remove'));
-- DELETE FROM `sys_permission` WHERE `perm_code` IN ('rag:history:list', 'rag:history:remove');
-- DROP TABLE IF EXISTS `kb_rag_query_history`;
