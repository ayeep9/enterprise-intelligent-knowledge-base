-- ===================================================================
-- 【P5-05】向量重建子项重试次数（kb_vector_rebuild_job_item.retry_times）
--
-- 【问题】
--   P5-04 的 retrigger 只按"子项是否 FAILED"决定要不要重跑，没有任何次数限制。
--   当某个知识库的数据/网络本身有问题时，它会稳定失败：运维点一次、跑一遍、又失败，
--   每点一次都要把该库所有切片重新提交一遍向量化。这类"人肉无限重试"往往要到
--   向量服务被打满才会被发现。
--
-- 【口径】
--   retry_times 记录"这个子项被人工重触发了几次"，不是"自动重试了几次"——
--   本项目没有自动重试（失败即 FAILED，等人决定），所以计数就等于运维动作次数。
--   上限由 app.rag.vector.rebuild.max-item-retry 控制（默认 3，见 application.yml）。
--
-- 【为什么用 information_schema + PREPARE】
--   MySQL 8 不支持 ADD COLUMN IF NOT EXISTS；迁移脚本要能重复执行（手工补跑、回滚重放），
--   所以先查列是否存在，存在就只输出 skipped，不存在才真正 ALTER。
--
-- 【兼容】
--   DEFAULT 0 + NOT NULL：存量历史子项自动读成 0（"还没重试过"），
--   因此老任务仍可正常重试 3 次，不需要数据回填。
--
-- 执行：mysql --default-character-set=utf8mb4 -h 127.0.0.1 -u <user> kb_db < db/40-vector-rebuild-item-retry.sql
-- ===================================================================

SET @retry_col_exists := (
    SELECT COUNT(*) FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE()
       AND TABLE_NAME = 'kb_vector_rebuild_job_item'
       AND COLUMN_NAME = 'retry_times'
);

SET @retry_ddl := IF(@retry_col_exists = 0,
    'ALTER TABLE kb_vector_rebuild_job_item ADD COLUMN retry_times INT NOT NULL DEFAULT 0 AFTER chunk_finished',
    'SELECT 1 AS retry_column_skipped');

PREPARE retry_stmt FROM @retry_ddl;
EXECUTE retry_stmt;
DEALLOCATE PREPARE retry_stmt;

-- -------------------------------------------------------------------
-- 自检：列存在 + 存量行计数
-- -------------------------------------------------------------------
SELECT COUNT(*) AS retry_column_ready
  FROM information_schema.COLUMNS
 WHERE TABLE_SCHEMA = DATABASE()
   AND TABLE_NAME = 'kb_vector_rebuild_job_item'
   AND COLUMN_NAME = 'retry_times';

SELECT COUNT(*) AS items_total,
       COALESCE(SUM(CASE WHEN retry_times > 0 THEN 1 ELSE 0 END), 0) AS items_retried
  FROM kb_vector_rebuild_job_item;
