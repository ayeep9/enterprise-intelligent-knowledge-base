-- ===================================================================
-- 08. 向量删除死信表（Milvus 删除失败的补偿队列）
--
-- 【背景：为什么需要它】
--   文档删除链路是「MySQL 事务提交」+「Milvus 删除向量」两段式：
--   向量库是外部系统，网络抖动/临时不可用/Milvus 重启都会让第二段失败。
--   旧实现（VectorCleanupListener）只把异常记进日志、不重试不落库，
--   于是"MySQL 已删除、Milvus 仍残留"成为永久不一致：
--     * 检索会召回这些已删除文档的向量（占掉 topK 名额，表现为结果变少）；
--     * 无人知道有哪些文档需要补偿，只能人工排查。
--   本表把"删除失败"变成可重试、可观测、可归档的任务。
--
-- 【表设计要点】
--   * 无 deleted 逻辑删除列：它是任务队列，生命周期由 status 表达
--     （0=待重试 / 1=已成功 / 2=已归档），与 P1 审计清单的"无 deleted、无唯一索引 ⇒ 无风险"一致；
--   * chunk_ids 只用于排查追溯：Milvus 侧按 doc_id 过滤删除（kb_chunk 没有向量主键列），
--     因此真正驱动删除的是 doc_id；
--   * next_retry_time 支持退避：失败次数越多、下次重试越晚，避免故障期间打爆向量库。
--
-- 【幂等性】CREATE TABLE IF NOT EXISTS：存量库可重复执行，全新建库（docker initdb 按文件名
--   顺序执行 db/*.sql）也会自动创建，无需重复维护第二份 DDL。
--
-- 【回滚】
--   DROP TABLE IF EXISTS `kb_vector_delete_dl`;
--   （回滚前建议先把 status=0 的待重试记录人工清理完，回滚后这些删除失败将无法自动补偿）
-- ===================================================================

CREATE TABLE IF NOT EXISTS `kb_vector_delete_dl`
(
    `id`              BIGINT        NOT NULL COMMENT '主键（雪花ID）',
    `doc_id`          BIGINT        NOT NULL COMMENT '文档ID',
    `kb_id`           BIGINT                 DEFAULT NULL COMMENT '所属知识库ID（冗余，便于排查与按库归档）',
    `chunk_ids`       TEXT                   DEFAULT NULL COMMENT '对应的切片ID列表（逗号分隔，仅用于追溯）',
    `retry_count`     INT           NOT NULL DEFAULT 0 COMMENT '已重试次数',
    `max_retry`       INT           NOT NULL DEFAULT 5 COMMENT '最大重试次数，超限归档',
    `status`          TINYINT       NOT NULL DEFAULT 0 COMMENT '状态：0=待重试，1=已成功，2=已归档（超限放弃）',
    `error_msg`       VARCHAR(1000)          DEFAULT NULL COMMENT '最近一次失败原因',
    `next_retry_time` DATETIME               DEFAULT NULL COMMENT '下次可重试时间（退避）',
    `create_time`     DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time`     DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`id`),
    KEY `idx_vdl_status_next` (`status`, `next_retry_time`),
    KEY `idx_vdl_doc` (`doc_id`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_general_ci COMMENT ='向量删除死信表（Milvus 删除失败的补偿队列）';
