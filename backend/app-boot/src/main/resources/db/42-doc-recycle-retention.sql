-- ===================================================================
-- 42. 【P6-02 / D7+D11】文档回收站保留期 + 秒传覆盖上传
--
-- 【D7 要解决的问题：回收站是空壳】
--   删除文档时原实现会同时做三件"物理销毁"：
--     1) deleted = 1（逻辑删除元数据）
--     2) fileStorage.removeObject(objectKey)  ← 删 MinIO 文件本体
--     3) deleteChunksByDocument(id)           ← 删 kb_chunk 切片
--   于是回收站里只剩一行 kb_document 元数据；恢复时只能把 deleted 翻回 0，
--   文档没有文件、没有切片、没有向量 —— 恢复成功但内容为空（"空壳"）。
--
-- 【D7 的修正方向】
--   删除只打软删除标记，文件本体与切片保留；恢复时回填元数据并重建向量；
--   真正的物理清理由"回收站保留期"定时任务在过期后统一完成。
--   保留期需要一个可靠的时间基准，而 kb_document 原本没有 delete_time 列
--   （列表里的"删除时间"取的是 update_time，不可靠：update_time 会被后续
--    任意更新刷掉）。因此本迁移新增 delete_time。
--
-- 【D11 要解决的问题：秒传冲突无法覆盖】
--   同库同 MD5 的存活文档由 uk_kb_alive_file_md5 保证唯一。用户想"用新上传
--   覆盖旧文档"时，秒传分支直接返回旧文档，前端没有覆盖入口，只能先删再传。
--   覆盖语义必须随上传任务一起持久化（checkUpload 决定、completeUpload 执行），
--   否则进程重启/断点续传后覆盖意图丢失。因此 kb_upload_task 新增 overwrite。
--
-- 【幂等性】列与索引均先查 information_schema 再执行，存量库可重复执行；
--   全新建库走 db/03-document.sql（已同步新结构）不会重复 ALTER。
--
-- 【执行】mysql --default-character-set=utf8mb4 -h 127.0.0.1 -u <user> kb_db < db/42-doc-recycle-retention.sql
-- ===================================================================

-- -------------------------------------------------------------------
-- 1) kb_document.delete_time：软删除时间（回收站保留期的计算基准）
-- -------------------------------------------------------------------
SET @col_exists := (SELECT COUNT(*) FROM information_schema.COLUMNS
                    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_document'
                      AND COLUMN_NAME = 'delete_time');
SET @ddl := IF(@col_exists = 0,
    'ALTER TABLE `kb_document` ADD COLUMN `delete_time` DATETIME NULL COMMENT ''软删除时间（回收站保留期计算基准；恢复时置空）'' AFTER `deleted`',
    'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- -------------------------------------------------------------------
-- 2) 保留期清理用的索引：按 (deleted, delete_time) 扫描过期回收站数据
-- -------------------------------------------------------------------
SET @idx_exists := (SELECT COUNT(DISTINCT INDEX_NAME) FROM information_schema.STATISTICS
                    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_document'
                      AND INDEX_NAME = 'idx_doc_deleted_time');
SET @ddl := IF(@idx_exists = 0,
    'ALTER TABLE `kb_document` ADD KEY `idx_doc_deleted_time` (`deleted`, `delete_time`)',
    'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- -------------------------------------------------------------------
-- 3) 存量回收站行回填 delete_time
--    说明：历史行没有记录真实删除时间，这里用 update_time 近似（删除动作当时
--    确实刷新过 update_time）。回填只影响保留期起点，不会误删新数据。
-- -------------------------------------------------------------------
UPDATE `kb_document`
   SET `delete_time` = `update_time`
 WHERE `deleted` = 1
   AND `delete_time` IS NULL;

-- -------------------------------------------------------------------
-- 4) kb_upload_task.overwrite：覆盖上传意图（0=普通上传，1=覆盖同 MD5 存活文档）
-- -------------------------------------------------------------------
SET @col_exists := (SELECT COUNT(*) FROM information_schema.COLUMNS
                    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_upload_task'
                      AND COLUMN_NAME = 'overwrite');
SET @ddl := IF(@col_exists = 0,
    'ALTER TABLE `kb_upload_task` ADD COLUMN `overwrite` TINYINT NOT NULL DEFAULT 0 COMMENT ''是否覆盖上传：0=普通（命中秒传直接返回），1=覆盖同 MD5 存活文档'' AFTER `status`',
    'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- -------------------------------------------------------------------
-- 5) 结果自检
-- -------------------------------------------------------------------
SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT
  FROM information_schema.COLUMNS
 WHERE TABLE_SCHEMA = DATABASE()
   AND (TABLE_NAME = 'kb_document' AND COLUMN_NAME = 'delete_time'
     OR TABLE_NAME = 'kb_upload_task' AND COLUMN_NAME = 'overwrite')
 ORDER BY TABLE_NAME, COLUMN_NAME;

SELECT COUNT(1) AS recycle_rows_with_delete_time FROM `kb_document`
 WHERE `deleted` = 1 AND `delete_time` IS NOT NULL;

-- ===================================================================
-- ROLLBACK（回滚脚本：按需执行）
-- ===================================================================
-- ALTER TABLE `kb_document` DROP INDEX `idx_doc_deleted_time`;
-- ALTER TABLE `kb_document` DROP COLUMN `delete_time`;
-- ALTER TABLE `kb_upload_task` DROP COLUMN `overwrite`;
-- （回滚后回收站保留期清理任务将失去时间基准，请同时关闭 kb.doc.recycle.purge-enabled）
