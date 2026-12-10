-- ===================================================================
-- 26. 【P2-26】异步任务中心：任务记录表 kb_async_task + 权限码
--
-- 【背景】
--   系统里已有多个耗时操作（文档批量恢复、批量永久删除、知识库计数全量重算、审计巡检…），
--   其中批量操作此前只把进度写进 Redis（保留 7 天），**没有统一持久化**：
--   重启即丢、无法按类型/状态/时间/创建人检索、没有失败原因留存、也没有统一的任务详情入口。
--   P2-26 建立统一异步任务中心：任务元数据与进度落库，提供列表/详情/取消与过期清理。
--
-- 【本脚本内容】
--   ① 建表 kb_async_task（幂等：CREATE TABLE IF NOT EXISTS）
--   ② 建索引：创建人、任务状态、创建时间（幂等：逐索引查 information_schema）
--   ③ 权限码 async:task:list / async:task:cancel（幂等：NOT EXISTS 守护）
--   ④ 授权：ROLE_ADMIN(1) + ROLE_KB_MANAGER(2)
--   ⑤ 自检 SELECT + 回滚说明
--
-- 【注意】本脚本只新增表与权限，不改动任何既有表结构（约束要求：数据库新增仅新建表）。
--
-- 执行：mysql --default-character-set=utf8mb4 -h 127.0.0.1 -u <user> kb_db < db/26-async-task.sql
-- ===================================================================

-- -------------------------------------------------------------------
-- ① 任务记录表
-- -------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `kb_async_task` (
  `task_id`         VARCHAR(32)  NOT NULL                COMMENT '任务ID（UUID 去横线，32位）',
  `task_type`       VARCHAR(32)  NOT NULL                COMMENT '任务类型：DOC_BATCH_RESTORE/DOC_BATCH_PURGE/KB_COUNT_RECALC/AUDIT_INSPECT 等',
  `kb_id`           BIGINT       DEFAULT NULL            COMMENT '关联知识库ID（跨库任务为空）',
  `doc_ids`         TEXT         DEFAULT NULL            COMMENT '关联文档ID列表（JSON 数组，便于任务详情展示与复现）',
  `status`          VARCHAR(16)  NOT NULL DEFAULT 'PENDING' COMMENT '状态：PENDING/RUNNING/SUCCESS/FAILED/CANCELLED',
  `total_count`     INT          NOT NULL DEFAULT 0      COMMENT '总条目数',
  `processed_count` INT          NOT NULL DEFAULT 0      COMMENT '已完成条目数（含失败）',
  `failed_count`    INT          NOT NULL DEFAULT 0      COMMENT '失败条目数',
  `progress_percent` TINYINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '进度百分比 0~100（落库避免每次查询再算）',
  `error_summary`   VARCHAR(1000) DEFAULT NULL           COMMENT '异常堆栈摘要（截断保存，避免长文本入库）',
  `create_by`       VARCHAR(64)  DEFAULT NULL            COMMENT '创建人用户名',
  `create_time`     DATETIME     NOT NULL                COMMENT '创建时间',
  `end_time`        DATETIME     DEFAULT NULL            COMMENT '结束时间（终态才有值）',
  `expire_time`     DATETIME     DEFAULT NULL            COMMENT '过期清理时间（默认创建时间 + kb.async-task.expire-days 天）',
  PRIMARY KEY (`task_id`),
  KEY `idx_async_task_create_by` (`create_by`),
  KEY `idx_async_task_status` (`status`),
  KEY `idx_async_task_create_time` (`create_time`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '【P2-26】异步任务中心：统一任务记录与进度';

-- -------------------------------------------------------------------
-- ② 索引补齐（老库若表已存在但缺索引，这里逐条补；已存在则跳过）
-- -------------------------------------------------------------------
SET @db := DATABASE();

SET @sql := (SELECT IF(COUNT(1) = 0,
    'ALTER TABLE `kb_async_task` ADD KEY `idx_async_task_create_by` (`create_by`)', 'SELECT 1')
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'kb_async_task' AND INDEX_NAME = 'idx_async_task_create_by');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql := (SELECT IF(COUNT(1) = 0,
    'ALTER TABLE `kb_async_task` ADD KEY `idx_async_task_status` (`status`)', 'SELECT 1')
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'kb_async_task' AND INDEX_NAME = 'idx_async_task_status');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql := (SELECT IF(COUNT(1) = 0,
    'ALTER TABLE `kb_async_task` ADD KEY `idx_async_task_create_time` (`create_time`)', 'SELECT 1')
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'kb_async_task' AND INDEX_NAME = 'idx_async_task_create_time');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- -------------------------------------------------------------------
-- ③ 权限码（77 list / 78 cancel）
-- -------------------------------------------------------------------
INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 77, 'async:task:list', '异步任务查看', 'API', 1, NULL, NULL, 10, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'async:task:list');

INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 78, 'async:task:cancel', '异步任务取消', 'API', 1, NULL, NULL, 11, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'async:task:cancel');

-- -------------------------------------------------------------------
-- ④ 授权：ROLE_ADMIN(1) + ROLE_KB_MANAGER(2)
-- -------------------------------------------------------------------
INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 81, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'async:task:list'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 82, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'async:task:cancel'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 83, 2, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'async:task:list'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 2 AND rp.`permission_id` = p.`id`);

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 84, 2, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'async:task:cancel'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 2 AND rp.`permission_id` = p.`id`);

-- -------------------------------------------------------------------
-- ⑤ 自检
-- -------------------------------------------------------------------
SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT, COLUMN_COMMENT
  FROM information_schema.COLUMNS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_async_task'
 ORDER BY ORDINAL_POSITION;

SELECT INDEX_NAME, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) AS columns_in_index, NON_UNIQUE
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_async_task'
 GROUP BY INDEX_NAME, NON_UNIQUE
 ORDER BY INDEX_NAME;

SELECT p.`perm_code`, GROUP_CONCAT(rp.`role_id` ORDER BY rp.`role_id`) AS granted_role_ids
  FROM `sys_permission` p
  LEFT JOIN `sys_role_permission` rp ON rp.`permission_id` = p.`id`
 WHERE p.`perm_code` IN ('async:task:list', 'async:task:cancel')
 GROUP BY p.`perm_code`;

-- ===================================================================
-- ROLLBACK（回滚脚本：按需执行）
-- ===================================================================
-- DELETE FROM `sys_role_permission` WHERE `permission_id` IN
--   (SELECT `id` FROM `sys_permission` WHERE `perm_code` IN ('async:task:list', 'async:task:cancel'));
-- DELETE FROM `sys_permission` WHERE `perm_code` IN ('async:task:list', 'async:task:cancel');
-- DROP TABLE IF EXISTS `kb_async_task`;
