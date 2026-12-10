-- ===================================================================
-- 企业智能知识库系统 - 阶段4 切片建表脚本
-- 数据库：kb_db（MySQL 8.0 / InnoDB / utf8mb4）
--
-- 新增一张表：
--   kb_chunk   文档切片（解析与切片的产物，阶段5 将基于它做向量化）
--
-- ★ 设计说明：
--   1. 切片是「派生数据」而非业务实体：文档重新解析时会整批替换，
--      因此采用**物理删除**而非逻辑删除（逻辑删除会让切片表无限膨胀，
--      且每次查询都要带 deleted = 0 过滤，得不偿失）。
--   2. content 用 MEDIUMTEXT：单切片 512 token 远小于上限，
--      但留足余量以支持后续调整切片策略而不必改表。
--   3. uk_chunk_doc_index 保证同一文档内切片序号唯一，
--      重新解析时「先删后插」若出现并发也能被数据库兜住。
--   4. vector_status 为阶段5 预留：向量化是独立于解析的第二步，
--      需要能区分「已切片但未向量化」的切片以便重试/补齐。
--
-- 执行方式：
--   mysql -u你的账号 -p kb_db < 04-chunk.sql
-- ===================================================================

SET NAMES utf8mb4;
SET FOREIGN_KEY_CHECKS = 0;

DROP TABLE IF EXISTS `kb_chunk`;
CREATE TABLE `kb_chunk`
(
    `id`             BIGINT     NOT NULL COMMENT '主键（雪花ID）',
    `doc_id`         BIGINT     NOT NULL COMMENT '所属文档ID',
    `kb_id`          BIGINT     NOT NULL COMMENT '所属知识库ID（冗余，便于按库检索与权限下推）',
    `chunk_index`    INT        NOT NULL COMMENT '文档内切片序号，从 0 开始',
    `content`        MEDIUMTEXT NOT NULL COMMENT '切片正文',
    `content_length` INT        NOT NULL COMMENT '正文字符数',
    `char_start`     INT        NOT NULL COMMENT '在原文中的起始字符偏移（含）',
    `char_end`       INT        NOT NULL COMMENT '在原文中的结束字符偏移（不含）',
    `token_count`    INT        NOT NULL COMMENT '估算 token 数（见 TokenEstimator）',
    `vector_status`  TINYINT    NOT NULL DEFAULT 0 COMMENT '向量化状态：0=待向量化，1=已向量化，2=向量化失败（阶段5使用）',
    `create_time`    DATETIME   NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time`    DATETIME   NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `create_by`      BIGINT              DEFAULT NULL COMMENT '创建人ID',
    `update_by`      BIGINT              DEFAULT NULL COMMENT '更新人ID',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_chunk_doc_index` (`doc_id`, `chunk_index`),
    KEY `idx_chunk_kb` (`kb_id`),
    KEY `idx_chunk_doc` (`doc_id`),
    KEY `idx_chunk_vector_status` (`vector_status`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_general_ci COMMENT ='文档切片表';

SET FOREIGN_KEY_CHECKS = 1;
