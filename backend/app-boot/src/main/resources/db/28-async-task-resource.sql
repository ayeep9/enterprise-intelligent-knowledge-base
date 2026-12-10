-- ===================================================================
-- 28. 【P2-28】异步任务资源绑定：kb_async_task 增加 resource_type / resource_id
--
-- 【背景】
--   任务中心（P2-26）目前只在入口 Controller 校验权限；任务后台执行时脱离登录上下文，
--   查询任务详情也只按"功能权限"放行——拿到 taskId 就能看到别人知识库/文档的任务进度与详情。
--   P2-28 给任务绑定"它作用于哪个资源"，并在**用户查询任务**时做数据权限校验。
--
-- 【本脚本内容】
--   ① kb_async_task 增加 resource_type（KB / DOC / VECTOR_DL，允许 null=全局任务）
--   ② kb_async_task 增加 resource_id（对应 kbId / docId，允许 null）
--   ③ 联合索引 idx_resource(resource_type, resource_id)
--   全部为幂等补列/补索引（查 information_schema 判断），**无删表、无删数据**。
--
-- 【存量数据】历史任务两列均为 NULL → 统一视为"全局任务"，仅管理员可查看（不做数据权限校验），
--   与需求的风险边界一致。脚本不修改任何存量行的业务字段。
--
-- 执行：mysql --default-character-set=utf8mb4 -h 127.0.0.1 -u <user> kb_db < db/28-async-task-resource.sql
-- ===================================================================

SET @db := DATABASE();

-- -------------------------------------------------------------------
-- ① resource_type
-- -------------------------------------------------------------------
SET @sql := (SELECT IF(COUNT(1) = 0,
    'ALTER TABLE `kb_async_task` ADD COLUMN `resource_type` VARCHAR(16) NULL COMMENT ''绑定资源类型：KB/DOC/VECTOR_DL；NULL=全局任务'' AFTER `doc_ids`',
    'SELECT 1')
  FROM information_schema.COLUMNS
 WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'kb_async_task' AND COLUMN_NAME = 'resource_type');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- -------------------------------------------------------------------
-- ② resource_id
-- -------------------------------------------------------------------
SET @sql := (SELECT IF(COUNT(1) = 0,
    'ALTER TABLE `kb_async_task` ADD COLUMN `resource_id` BIGINT NULL COMMENT ''绑定资源ID：kbId 或 docId；NULL=全局任务'' AFTER `resource_type`',
    'SELECT 1')
  FROM information_schema.COLUMNS
 WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'kb_async_task' AND COLUMN_NAME = 'resource_id');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- -------------------------------------------------------------------
-- ③ 联合索引
-- -------------------------------------------------------------------
SET @sql := (SELECT IF(COUNT(1) = 0,
    'ALTER TABLE `kb_async_task` ADD KEY `idx_resource` (`resource_type`, `resource_id`)',
    'SELECT 1')
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'kb_async_task' AND INDEX_NAME = 'idx_resource');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- -------------------------------------------------------------------
-- ④ 自检
-- -------------------------------------------------------------------
SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_COMMENT
  FROM information_schema.COLUMNS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_async_task'
   AND COLUMN_NAME IN ('resource_type', 'resource_id')
 ORDER BY ORDINAL_POSITION;

SELECT INDEX_NAME, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) AS columns_in_index, NON_UNIQUE
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_async_task' AND INDEX_NAME = 'idx_resource'
 GROUP BY INDEX_NAME, NON_UNIQUE;

-- 存量任务资源绑定情况（预期：历史任务全部为 NULL，即"全局任务"）
SELECT COUNT(1) AS total_tasks,
       SUM(CASE WHEN resource_id IS NULL THEN 1 ELSE 0 END) AS global_tasks,
       SUM(CASE WHEN resource_id IS NOT NULL THEN 1 ELSE 0 END) AS bound_tasks
  FROM kb_async_task;

-- ===================================================================
-- ROLLBACK（回滚脚本：按需执行；回滚后任务退化为"全局任务"语义）
-- ===================================================================
-- ALTER TABLE `kb_async_task` DROP INDEX `idx_resource`;
-- ALTER TABLE `kb_async_task` DROP COLUMN `resource_id`;
-- ALTER TABLE `kb_async_task` DROP COLUMN `resource_type`;
