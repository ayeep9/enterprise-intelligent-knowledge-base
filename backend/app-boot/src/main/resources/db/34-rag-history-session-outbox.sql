-- ===================================================================
-- 34. 【P4-03】检索历史闭环：会话关联字段 + 异步落库本地消息表（outbox）
--
-- 【背景】实机测试发现两个问题：
--   ① 问答界面提问后，检索历史模块看不到记录：问答链路走 /api/chat/ask（Agent 编排），
--      完全不经过 RagQueryService，而检索历史唯一的写入点在 RagQueryService 里；
--   ② 检索历史异步落库失败只打一条 WARN 就丢了，没有任何重试兜底。
--
-- 【本脚本内容】
--   ① kb_rag_query_history 增加会话与检索策略相关列（全部可空，存量数据不受影响）：
--      session_id / retrieval_strategy / fusion_strategy / rerank_threshold / sources_json
--   ② 补索引 idx_rag_history_session（session_id, create_time）：会话展开回填按会话查
--   ③ 新建本地消息表 kb_rag_history_outbox：落库失败的记录先进这里，由后台任务重试，
--      超过最大次数标记 DEAD（死信），供运维排查
--
-- 【为什么用 outbox 而不是直接重试】重试要跨请求存活：请求线程早就返回了，
--   失败的任务必须落到一张持久化表里，否则重启即丢。表里存的是完整实体 JSON
--   （不含正文，与 kb_rag_query_history 口径一致），重试时反序列化再 insert。
--
-- 【幂等】所有 ALTER 都先查 information_schema；CREATE TABLE 用 IF NOT EXISTS。
-- 执行：mysql --default-character-set=utf8mb4 -h 127.0.0.1 -u <user> kb_db < db/34-rag-history-session-outbox.sql
-- ===================================================================

SET @db := DATABASE();

-- -------------------------------------------------------------------
-- ① 检索历史：会话与检索策略列（可空，逐列幂等追加）
-- -------------------------------------------------------------------
SET @sql := (SELECT IF(COUNT(1) = 0,
    'ALTER TABLE `kb_rag_query_history` ADD COLUMN `session_id` VARCHAR(64) NULL COMMENT ''【P4-03】会话ID（问答链路写入；检索接口为空）'' AFTER `user_id`', 'SELECT 1')
  FROM information_schema.COLUMNS
 WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'kb_rag_query_history' AND COLUMN_NAME = 'session_id');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql := (SELECT IF(COUNT(1) = 0,
    'ALTER TABLE `kb_rag_query_history` ADD COLUMN `retrieval_strategy` VARCHAR(16) NULL COMMENT ''【P4-03】检索策略：AUTO/VECTOR_ONLY/BM25_ONLY/MIX'' AFTER `search_mode`', 'SELECT 1')
  FROM information_schema.COLUMNS
 WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'kb_rag_query_history' AND COLUMN_NAME = 'retrieval_strategy');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql := (SELECT IF(COUNT(1) = 0,
    'ALTER TABLE `kb_rag_query_history` ADD COLUMN `fusion_strategy` VARCHAR(16) NULL COMMENT ''【P4-03】融合策略：RRF/WEIGHT_SUM'' AFTER `retrieval_strategy`', 'SELECT 1')
  FROM information_schema.COLUMNS
 WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'kb_rag_query_history' AND COLUMN_NAME = 'fusion_strategy');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql := (SELECT IF(COUNT(1) = 0,
    'ALTER TABLE `kb_rag_query_history` ADD COLUMN `rerank_threshold` DECIMAL(8,6) NULL COMMENT ''【P4-03】重排阈值（0 表示不过滤）'' AFTER `fusion_strategy`', 'SELECT 1')
  FROM information_schema.COLUMNS
 WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'kb_rag_query_history' AND COLUMN_NAME = 'rerank_threshold');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql := (SELECT IF(COUNT(1) = 0,
    'ALTER TABLE `kb_rag_query_history` ADD COLUMN `sources_json` VARCHAR(500) NULL COMMENT ''【P4-03】各检索源召回数（JSON，如 {"vector":3,"bm25":2}）'' AFTER `rerank_threshold`', 'SELECT 1')
  FROM information_schema.COLUMNS
 WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'kb_rag_query_history' AND COLUMN_NAME = 'sources_json');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- -------------------------------------------------------------------
-- ② 会话索引（会话展开回填：按 session_id + 时间倒序）
-- -------------------------------------------------------------------
SET @sql := (SELECT IF(COUNT(1) = 0,
    'ALTER TABLE `kb_rag_query_history` ADD KEY `idx_rag_history_session` (`session_id`, `create_time`)', 'SELECT 1')
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'kb_rag_query_history' AND INDEX_NAME = 'idx_rag_history_session');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- -------------------------------------------------------------------
-- ③ 本地消息表（outbox）：落库失败的重试载体
-- -------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `kb_rag_history_outbox` (
  `outbox_id`    BIGINT       NOT NULL                COMMENT '主键（雪花ID）',
  `history_id`   BIGINT       DEFAULT NULL            COMMENT '对应的检索历史ID（便于排查）',
  `payload_json` MEDIUMTEXT   NOT NULL                COMMENT '待落库的历史实体 JSON（不含正文，口径同 kb_rag_query_history）',
  `status`       VARCHAR(16)  NOT NULL DEFAULT 'PENDING' COMMENT '状态：PENDING=待重试 / DEAD=死信',
  `retry_count`  INT          NOT NULL DEFAULT 0      COMMENT '已重试次数',
  `last_error`   VARCHAR(500) DEFAULT NULL            COMMENT '最近一次失败原因（截断）',
  `next_retry_at` DATETIME    NOT NULL                COMMENT '下次可重试时间',
  `create_time`  DATETIME     NOT NULL                COMMENT '创建时间',
  `update_time`  DATETIME     NOT NULL                COMMENT '更新时间',
  PRIMARY KEY (`outbox_id`),
  KEY `idx_hist_outbox_status_time` (`status`, `next_retry_at`),
  KEY `idx_hist_outbox_history` (`history_id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '【P4-03】检索历史异步落库本地消息表（失败重试/死信）';

-- 存量表补索引（表已存在但缺索引时补齐）
SET @sql := (SELECT IF(COUNT(1) = 0,
    'ALTER TABLE `kb_rag_history_outbox` ADD KEY `idx_hist_outbox_status_time` (`status`, `next_retry_at`)', 'SELECT 1')
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'kb_rag_history_outbox' AND INDEX_NAME = 'idx_hist_outbox_status_time');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- -------------------------------------------------------------------
-- ④ 自检
-- -------------------------------------------------------------------
SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE
  FROM information_schema.COLUMNS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_rag_query_history'
   AND COLUMN_NAME IN ('session_id','retrieval_strategy','fusion_strategy','rerank_threshold','sources_json')
 ORDER BY ORDINAL_POSITION;

SELECT COUNT(1) AS outbox_table_exists
  FROM information_schema.TABLES
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_rag_history_outbox';
