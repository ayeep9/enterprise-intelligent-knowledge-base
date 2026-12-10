-- ===================================================================
-- 【P5-03】向量集合重建任务持久化（kb_vector_rebuild_job）
--
-- 【问题】
--   P5-02 的 /api/rag/vector/rebuild-collection 只把 jobId 留在返回体和日志里，
--   任务本身没有任何落库。服务一重启：
--     ① jobId 再也查不到，运维无法追溯"昨晚那次重建到底跑完没有"；
--     ② 重建已把集合删了、切片也已标记为待向量化，但异步重向量化是内存任务，
--        重启即丢——于是向量路静默空窗，只能靠人发现检索结果变少。
--
-- 【本脚本内容】
--   建一张只存"任务元数据"的表：
--     · 任务身份：job_id / trigger_user / confirm / create_time / finish_time
--     · 任务参数：target_dimension / knowledge_base_ids(JSON)
--     · 任务进度：chunk_total / chunk_finished / status / error_msg
--   进度由 watchdog 周期性回算（数 kb_chunk 里对应库已完成的切片），
--   重启后 RUNNING 任务会被自动加载并续跑。
--
-- 【为什么不在表里存向量明细】
--   切片正文与向量仍在 kb_chunk / Milvus，本表只放"任务账本"。
--   存明细会让这张表随数据量膨胀，且与 kb_chunk 形成第二份真值。
--
-- 【幂等】
--   CREATE TABLE IF NOT EXISTS + 索引也 IF NOT EXISTS 语义（MySQL 8 不支持
--   CREATE INDEX IF NOT EXISTS，索引直接写在建表语句里）。
--
-- 执行：mysql --default-character-set=utf8mb4 -h 127.0.0.1 -u <user> kb_db < db/37-vector-rebuild-job.sql
-- ===================================================================

CREATE TABLE IF NOT EXISTS `kb_vector_rebuild_job` (
  `job_id`              VARCHAR(64)  NOT NULL                COMMENT '任务ID（rebuild-时间戳-uuid8）',
  `target_dimension`    INT          NOT NULL DEFAULT 0      COMMENT '目标向量维度',
  `status`              VARCHAR(16)  NOT NULL DEFAULT 'INIT' COMMENT 'INIT/RUNNING/SUCCESS/FAILED/ROLLBACK',
  `knowledge_base_ids`  TEXT         NULL                    COMMENT '参与重建的知识库ID（JSON 数组）',
  `chunk_total`         INT          NOT NULL DEFAULT 0      COMMENT '本次需要重向量化的切片总数',
  `chunk_finished`      INT          NOT NULL DEFAULT 0      COMMENT '已完成向量化的切片数（watchdog 回算）',
  `trigger_user`        VARCHAR(64)  NULL                    COMMENT '触发人（管理员）',
  `confirm`             TINYINT(1)   NOT NULL DEFAULT 1      COMMENT '是否人工确认（记录口径，默认 1）',
  `create_time`         DATETIME     NOT NULL                COMMENT '创建时间',
  `update_time`         DATETIME     NULL                    COMMENT '最近进度更新时间',
  `finish_time`         DATETIME     NULL                    COMMENT '结束时间（成功/失败/回滚）',
  `error_msg`           VARCHAR(500) NULL                    COMMENT '失败原因（截断 500）',
  PRIMARY KEY (`job_id`),
  KEY `idx_rebuild_job_status_time` (`status`, `create_time`),
  KEY `idx_rebuild_job_create_time` (`create_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci
  COMMENT='【P5-03】向量集合重建任务账本（只存元数据与进度）';

-- 自检：表已就位且为空
SELECT COUNT(*) AS rebuild_job_rows FROM `kb_vector_rebuild_job`;
