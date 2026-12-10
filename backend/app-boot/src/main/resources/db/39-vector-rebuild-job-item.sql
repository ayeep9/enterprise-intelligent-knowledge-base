-- ---------------------------------------------------------------------------
-- 【P5-04】向量重建任务子项表：按知识库粒度记录进度
--
-- 为什么要有子表：
--   P5-03 的账本只有全局 chunk_finished，多库一起重建时，运维只能看到"总数没走完"，
--   却不知道该等谁、该查谁。把每个知识库拆成一条子记录后，进度、失败原因、耗时
--   都能落到具体的库上，重触发也才有"只重试失败的库"的依据。
--
-- 设计边界：
--   1. 子表只记录"任务调度层面"的进度，向量数据仍在 kb_chunk；
--   2. Milvus 集合的生命周期绑定主任务创建阶段，重触发不会重建集合；
--   3. 外键级联删除：主任务被清理时子项一起走，避免孤儿行；
--   4. 幂等：重复执行不报错（IF NOT EXISTS + 外键名固定）。
-- ---------------------------------------------------------------------------

CREATE TABLE IF NOT EXISTS kb_vector_rebuild_job_item (
    id             BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    job_id         VARCHAR(64)  NOT NULL COMMENT '所属重建任务ID',
    kb_id          BIGINT       NOT NULL COMMENT '知识库ID',
    kb_name        VARCHAR(128) NULL COMMENT '知识库名称（快照，库改名不影响历史）',
    status         VARCHAR(16)  NOT NULL DEFAULT 'INIT' COMMENT 'INIT/RUNNING/SUCCESS/FAILED',
    chunk_total    INT          NOT NULL DEFAULT 0 COMMENT '该库切片总数',
    chunk_finished INT          NOT NULL DEFAULT 0 COMMENT '该库已完成向量化切片数',
    error_msg      VARCHAR(500) NULL COMMENT '失败原因',
    create_time    DATETIME     NULL COMMENT '计时起点（重触发时重置）',
    finish_time    DATETIME     NULL COMMENT '结束时间',
    PRIMARY KEY (id),
    KEY idx_rebuild_item_job (job_id),
    KEY idx_rebuild_item_job_status (job_id, status),
    KEY idx_rebuild_item_kb (kb_id),
    CONSTRAINT fk_rebuild_item_job FOREIGN KEY (job_id)
        REFERENCES kb_vector_rebuild_job (job_id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_general_ci
  COMMENT = '向量重建任务子项（按知识库）';
-- 注意：COLLATE 必须与父表 kb_vector_rebuild_job 一致（P5-03 建表时是 utf8mb4_general_ci，
-- 而 MySQL 8 的服务端默认是 utf8mb4_0900_ai_ci）。不写 COLLATE 会报
-- ERROR 3780: Referencing column 'job_id' and referenced column 'job_id' are incompatible。

-- 自检：表与索引是否就绪
SELECT COUNT(*) AS rebuild_item_table_ready
FROM information_schema.TABLES
WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_vector_rebuild_job_item';
