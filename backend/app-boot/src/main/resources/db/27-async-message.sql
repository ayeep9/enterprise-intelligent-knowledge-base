-- ===================================================================
-- 27. 【P2-27】异步任务告警：站内消息表 kb_async_message + 权限码
--
-- 【背景】
--   P2-26 建立了异步任务中心（任务落库、进度查看、取消），但任务失败后没有主动通知：
--   管理员只能自己进页面翻。P2-27 增加"站内消息"告警：任务失败、任务长时间卡住时，
--   给任务创建人推一条站内消息，并提供消息中心页面查看与标记已读。
--
-- 【本脚本内容】
--   ① 建表 kb_async_message（幂等：CREATE TABLE IF NOT EXISTS）
--   ② 索引：接收人、已读标记（幂等：逐索引查 information_schema）
--   ③ 权限码 async:msg:list / async:msg:read（幂等：NOT EXISTS 守护）
--   ④ 授权：ROLE_ADMIN(1) + ROLE_KB_MANAGER(2)
--   ⑤ 自检 SELECT + 回滚说明
--
-- 【注意】本脚本只新增消息表与权限；kb_async_task 结构不变（卡住告警的去重靠"同任务同标题消息已存在"判断，
--   因此无需给任务表加字段）。
--
-- 执行：mysql --default-character-set=utf8mb4 -h 127.0.0.1 -u <user> kb_db < db/27-async-message.sql
-- ===================================================================

-- -------------------------------------------------------------------
-- ① 消息表
-- -------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `kb_async_message` (
  `msg_id`      BIGINT       NOT NULL                COMMENT '消息ID（雪花ID）',
  `task_id`     VARCHAR(32)  DEFAULT NULL            COMMENT '关联异步任务ID（可空：非任务类通知）',
  `title`       VARCHAR(200) NOT NULL                COMMENT '消息标题',
  `content`     VARCHAR(1000) DEFAULT NULL           COMMENT '消息正文（含失败原因摘要等）',
  `read_flag`   TINYINT(1)   NOT NULL DEFAULT 0      COMMENT '是否已读：0=未读，1=已读',
  `receiver_id` BIGINT       NOT NULL                COMMENT '接收人用户ID（任务创建人）',
  `create_time` DATETIME     NOT NULL                COMMENT '创建时间',
  PRIMARY KEY (`msg_id`),
  KEY `idx_async_msg_receiver` (`receiver_id`),
  KEY `idx_async_msg_read_flag` (`read_flag`),
  KEY `idx_async_msg_create_time` (`create_time`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '【P2-27】异步任务告警站内消息';

-- -------------------------------------------------------------------
-- ② 索引补齐（老库若表已存在但缺索引，逐条补；已存在则跳过）
-- -------------------------------------------------------------------
SET @db := DATABASE();

SET @sql := (SELECT IF(COUNT(1) = 0,
    'ALTER TABLE `kb_async_message` ADD KEY `idx_async_msg_receiver` (`receiver_id`)', 'SELECT 1')
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'kb_async_message' AND INDEX_NAME = 'idx_async_msg_receiver');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql := (SELECT IF(COUNT(1) = 0,
    'ALTER TABLE `kb_async_message` ADD KEY `idx_async_msg_read_flag` (`read_flag`)', 'SELECT 1')
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'kb_async_message' AND INDEX_NAME = 'idx_async_msg_read_flag');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql := (SELECT IF(COUNT(1) = 0,
    'ALTER TABLE `kb_async_message` ADD KEY `idx_async_msg_create_time` (`create_time`)', 'SELECT 1')
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'kb_async_message' AND INDEX_NAME = 'idx_async_msg_create_time');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- -------------------------------------------------------------------
-- ③ 权限码（79 list / 80 read）
-- -------------------------------------------------------------------
INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 79, 'async:msg:list', '任务告警消息查看', 'API', 1, NULL, NULL, 12, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'async:msg:list');

INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 80, 'async:msg:read', '任务告警消息标记已读', 'API', 1, NULL, NULL, 13, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'async:msg:read');

-- -------------------------------------------------------------------
-- ④ 授权：ROLE_ADMIN(1) + ROLE_KB_MANAGER(2)
-- -------------------------------------------------------------------
INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 85, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'async:msg:list'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 86, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'async:msg:read'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 87, 2, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'async:msg:list'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.role_id = 2 AND rp.permission_id = p.`id`);

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 88, 2, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'async:msg:read'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.role_id = 2 AND rp.permission_id = p.`id`);

-- -------------------------------------------------------------------
-- ⑤ 自检
-- -------------------------------------------------------------------
SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT
  FROM information_schema.COLUMNS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_async_message'
 ORDER BY ORDINAL_POSITION;

SELECT INDEX_NAME, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) AS columns_in_index, NON_UNIQUE
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_async_message'
 GROUP BY INDEX_NAME, NON_UNIQUE
 ORDER BY INDEX_NAME;

SELECT p.`perm_code`, GROUP_CONCAT(rp.`role_id` ORDER BY rp.`role_id`) AS granted_role_ids
  FROM `sys_permission` p
  LEFT JOIN `sys_role_permission` rp ON rp.`permission_id` = p.`id`
 WHERE p.`perm_code` IN ('async:msg:list', 'async:msg:read')
 GROUP BY p.`perm_code`;

-- ===================================================================
-- ROLLBACK（回滚脚本：按需执行）
-- ===================================================================
-- DELETE FROM `sys_role_permission` WHERE `permission_id` IN
--   (SELECT `id` FROM `sys_permission` WHERE `perm_code` IN ('async:msg:list', 'async:msg:read'));
-- DELETE FROM `sys_permission` WHERE `perm_code` IN ('async:msg:list', 'async:msg:read');
-- DROP TABLE IF EXISTS `kb_async_message`;
