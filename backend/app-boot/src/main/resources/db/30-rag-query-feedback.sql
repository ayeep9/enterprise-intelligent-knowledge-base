-- ===================================================================
-- 30. 【P3-09】检索结果用户反馈：kb_rag_query_feedback + 权限码
--
-- 【背景】
--   P3-08 让"用户搜过什么、召回了哪些分片"可以回看，但**无法判断检索质量好不好**：
--   指标只能看到"召回了几条"，看不到"用户觉得这几条对不对"。P3-09 增加点赞/点踩反馈，
--   为后续 RAG 质量评估（离线评估集、召回策略调优、rerank 权重回归）提供**真实用户标注**。
--
-- 【本脚本内容】
--   ① 建表 kb_rag_query_feedback（幂等：CREATE TABLE IF NOT EXISTS）
--   ② 索引补齐：idx_history_id（关联检索历史）、idx_user_history（用户+历史记录唯一约束）
--      —— 幂等：逐索引查 information_schema，老库缺索引自动补
--   ③ 权限码 rag:feedback:submit / rag:feedback:list（幂等：NOT EXISTS 守护）
--   ④ 授权：submit → 三个内置角色（人人可反馈自己的检索）；
--           list   → 仅 ROLE_ADMIN(1)（管理员查看全量反馈）
--   ⑤ 自检 SELECT + 回滚说明
--
-- 【设计要点】
--   * **不使用数据库物理外键**：query_history_id 只做逻辑关联，关联校验由业务代码完成
--     （需求约束；也避免了物理外键在清理/归档历史时的级联副作用）。
--   * **唯一约束做在数据库层**：UNIQUE(user_id, query_history_id) —— "一条检索记录同一用户
--     只能有一条反馈"这条业务规则，不能只靠"先查再插"的应用层判断（并发下会穿透），
--     必须由唯一索引兜底，应用层捕获冲突后转为"更新"语义。
--   * 本脚本**只新增这一张表**，不 ALTER 任何已有表（含 kb_rag_query_history）。
--
-- 执行：mysql --default-character-set=utf8mb4 -h 127.0.0.1 -u <user> kb_db < db/30-rag-query-feedback.sql
-- ===================================================================

-- -------------------------------------------------------------------
-- ① 反馈表
-- -------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `kb_rag_query_feedback` (
  `id`               BIGINT       NOT NULL               COMMENT '主键（雪花ID）',
  `query_history_id` BIGINT       NOT NULL               COMMENT '关联 kb_rag_query_history.id（逻辑外键，不建物理外键）',
  `user_id`          BIGINT       NOT NULL               COMMENT '反馈提交人用户ID',
  `feedback_type`    VARCHAR(16)  NOT NULL               COMMENT '反馈类型：like=点赞 / dislike=点踩',
  `feedback_comment` VARCHAR(500) DEFAULT NULL           COMMENT '文字反馈（可选，超长截断后入库）',
  `create_time`      DATETIME     NOT NULL               COMMENT '首次提交时间',
  `update_time`      DATETIME     NOT NULL               COMMENT '最近更新时间（切换点赞/点踩或补充评语）',
  PRIMARY KEY (`id`),
  KEY `idx_history_id` (`query_history_id`),
  UNIQUE KEY `idx_user_history` (`user_id`, `query_history_id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '【P3-09】RAG 检索结果用户反馈（点赞/点踩，用于检索质量评估）';

-- -------------------------------------------------------------------
-- ② 索引补齐（表已存在但缺索引时补；已存在则跳过）
-- -------------------------------------------------------------------
SET @db := DATABASE();

SET @sql := (SELECT IF(COUNT(1) = 0,
    'ALTER TABLE `kb_rag_query_feedback` ADD KEY `idx_history_id` (`query_history_id`)', 'SELECT 1')
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'kb_rag_query_feedback' AND INDEX_NAME = 'idx_history_id');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 唯一约束：一条检索记录，同一用户只能有一条反馈（重复执行时已存在则跳过）
SET @sql := (SELECT IF(COUNT(1) = 0,
    'ALTER TABLE `kb_rag_query_feedback` ADD UNIQUE KEY `idx_user_history` (`user_id`, `query_history_id`)', 'SELECT 1')
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'kb_rag_query_feedback' AND INDEX_NAME = 'idx_user_history');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- -------------------------------------------------------------------
-- ③ 权限码（83 submit / 84 list）
-- -------------------------------------------------------------------
INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 83, 'rag:feedback:submit', '检索反馈提交', 'API', 1, NULL, NULL, 14, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'rag:feedback:submit');

INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 84, 'rag:feedback:list', '检索反馈查看', 'API', 1, NULL, NULL, 15, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'rag:feedback:list');

-- -------------------------------------------------------------------
-- ④ 授权
--    submit：ROLE_ADMIN(1) + ROLE_KB_MANAGER(2) + ROLE_KB_VIEWER(3)（人人可反馈自己的检索）
--    list  ：仅 ROLE_ADMIN(1)（全量反馈属运营/评估数据，不对普通用户开放）
-- -------------------------------------------------------------------
INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 95, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'rag:feedback:submit'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 96, 2, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'rag:feedback:submit'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.role_id = 2 AND rp.permission_id = p.`id`);

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 97, 3, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'rag:feedback:submit'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.role_id = 3 AND rp.permission_id = p.`id`);

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 98, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'rag:feedback:list'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.role_id = 1 AND rp.permission_id = p.`id`);

-- -------------------------------------------------------------------
-- ⑤ 自检
-- -------------------------------------------------------------------
SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT, COLUMN_COMMENT
  FROM information_schema.COLUMNS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_rag_query_feedback'
 ORDER BY ORDINAL_POSITION;

SELECT INDEX_NAME, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) AS columns_in_index, NON_UNIQUE
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_rag_query_feedback'
 GROUP BY INDEX_NAME, NON_UNIQUE
 ORDER BY INDEX_NAME;

-- 应看到 rag:feedback:submit 授予 1、2、3；rag:feedback:list 仅授予 1
SELECT p.`perm_code`, GROUP_CONCAT(rp.`role_id` ORDER BY rp.`role_id`) AS granted_role_ids
  FROM `sys_permission` p
  LEFT JOIN `sys_role_permission` rp ON rp.`permission_id` = p.`id`
 WHERE p.`perm_code` IN ('rag:feedback:submit', 'rag:feedback:list')
 GROUP BY p.`perm_code`;

-- ===================================================================
-- ROLLBACK（回滚脚本：按需执行）
-- ===================================================================
-- DELETE FROM `sys_role_permission` WHERE `permission_id` IN
--   (SELECT `id` FROM `sys_permission` WHERE `perm_code` IN ('rag:feedback:submit', 'rag:feedback:list'));
-- DELETE FROM `sys_permission` WHERE `perm_code` IN ('rag:feedback:submit', 'rag:feedback:list');
-- DROP TABLE IF EXISTS `kb_rag_query_feedback`;
