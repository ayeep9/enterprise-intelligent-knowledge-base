-- ===================================================================
-- 企业智能知识库系统 - 阶段3 文档模块建表脚本
-- 数据库：kb_db（MySQL 8.0 / InnoDB / utf8mb4）
--
-- 新增两张表：
--   kb_document       文档元数据
--   kb_upload_task    分片上传任务（支撑秒传与断点续传）
--
-- ★ 关于「为什么 kb_document 上没有 (kb_id, file_md5) 唯一索引」：
--   秒传依赖「同一知识库内 file_md5 唯一」，直觉上应该建唯一索引。但本表使用
--   逻辑删除（deleted 0/1），唯一索引会带来致命副作用：
--     删除文件 → deleted 置 1 → 再次上传同一文件 → 再次删除时 UPDATE 会把
--     deleted 置 1，与已存在的 (kb_id, md5, 1) 记录冲突，直接报主键重复。
--   因此这里只建普通索引，唯一性在服务层按 deleted = 0 校验。
--   代价是并发上传同一文件时存在极小概率的重复插入窗口，对知识库场景可接受。
--
-- 执行方式：
--   mysql -u你的账号 -p kb_db < 03-document.sql
-- ===================================================================

SET NAMES utf8mb4;
SET FOREIGN_KEY_CHECKS = 0;

-- -------------------------------------------------------------------
-- 1. 文档表
-- -------------------------------------------------------------------
DROP TABLE IF EXISTS `kb_document`;
CREATE TABLE `kb_document`
(
    `id`           BIGINT       NOT NULL COMMENT '主键（雪花ID）',
    `kb_id`        BIGINT       NOT NULL COMMENT '所属知识库ID',
    `file_name`    VARCHAR(255) NOT NULL COMMENT '原始文件名（含扩展名）',
    `file_ext`     VARCHAR(32)           DEFAULT NULL COMMENT '扩展名（小写，不含点）',
    `content_type` VARCHAR(128)          DEFAULT NULL COMMENT 'MIME 类型',
    `file_size`    BIGINT       NOT NULL DEFAULT 0 COMMENT '文件大小（字节）',
    `file_md5`     CHAR(32)     NOT NULL COMMENT '文件内容 MD5（秒传与去重依据）',
    `bucket`       VARCHAR(64)  NOT NULL COMMENT '所在存储桶',
    `object_key`   VARCHAR(512) NOT NULL COMMENT '对象键（对象存储中的完整路径）',
    `status`       TINYINT      NOT NULL DEFAULT 0 COMMENT '解析状态：0=待解析，1=解析中，2=解析成功，3=解析失败',
    `chunk_count`  INT          NOT NULL DEFAULT 0 COMMENT '切片数量（阶段4 填充）',
    `error_msg`    VARCHAR(500)          DEFAULT NULL COMMENT '解析失败原因',
    `uploader_id`  BIGINT       NOT NULL COMMENT '上传人用户ID',
    `remark`       VARCHAR(255)          DEFAULT NULL COMMENT '备注',
    `create_time`  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time`  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `create_by`    BIGINT                DEFAULT NULL COMMENT '创建人ID',
    `update_by`    BIGINT                DEFAULT NULL COMMENT '更新人ID',
    `deleted`      TINYINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除：0=正常，1=已删除',
    -- 【P6-02/D7】软删除时间：回收站保留期的计算基准；恢复时置空
    `delete_time`  DATETIME              DEFAULT NULL COMMENT '软删除时间（回收站保留期计算基准；恢复时置空）',
    `alive_file_md5` CHAR(32) GENERATED ALWAYS AS (IF(`deleted` = 0, `file_md5`, NULL)) STORED COMMENT '存活行内容MD5：已删除为 NULL，供唯一索引只约束存活行',
    PRIMARY KEY (`id`),
    -- 秒传去重的并发兜底：同知识库 + 同内容 MD5 存活文档唯一（已删除行不参与，可重新上传）
    UNIQUE KEY `uk_kb_alive_file_md5` (`kb_id`, `alive_file_md5`),
    KEY `idx_doc_kb_md5` (`kb_id`, `file_md5`),
    KEY `idx_doc_kb_status` (`kb_id`, `status`),
    KEY `idx_doc_uploader` (`uploader_id`),
    -- 【P6-02/D7】回收站保留期清理：按 (deleted, delete_time) 扫描过期数据
    KEY `idx_doc_deleted_time` (`deleted`, `delete_time`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_general_ci COMMENT ='知识库文档表';

-- -------------------------------------------------------------------
-- 2. 分片上传任务表
--    设计要点：**不在本表记录"已上传了哪些分片"**。
--    已上传分片以对象存储的 listParts 为准（服务端权威状态），
--    避免数据库与存储两边状态漂移；本表只保存续传所需的上下文。
-- -------------------------------------------------------------------
DROP TABLE IF EXISTS `kb_upload_task`;
CREATE TABLE `kb_upload_task`
(
    `id`           BIGINT       NOT NULL COMMENT '主键（雪花ID）',
    `kb_id`        BIGINT       NOT NULL COMMENT '目标知识库ID',
    `upload_id`    VARCHAR(256) NOT NULL COMMENT '对象存储的分片上传ID',
    `bucket`       VARCHAR(64)  NOT NULL COMMENT '存储桶',
    `object_key`   VARCHAR(512) NOT NULL COMMENT '对象键',
    `file_name`    VARCHAR(255) NOT NULL COMMENT '原始文件名',
    `file_ext`     VARCHAR(32)           DEFAULT NULL COMMENT '扩展名',
    `content_type` VARCHAR(128)          DEFAULT NULL COMMENT 'MIME 类型',
    `file_size`    BIGINT       NOT NULL COMMENT '文件总大小（字节）',
    `file_md5`     CHAR(32)     NOT NULL COMMENT '文件内容 MD5',
    `chunk_size`   INT          NOT NULL COMMENT '分片大小（字节）',
    `total_chunks` INT          NOT NULL COMMENT '分片总数',
    `status`       TINYINT      NOT NULL DEFAULT 0 COMMENT '任务状态：0=进行中，1=已完成，2=已中止，3=已过期',
    -- 【P6-02/D11】覆盖上传意图：随任务持久化，completeUpload 时据此软删同 MD5 存活文档
    `overwrite`    TINYINT      NOT NULL DEFAULT 0 COMMENT '是否覆盖上传：0=普通（命中秒传直接返回），1=覆盖同 MD5 存活文档',
    `uploader_id`  BIGINT       NOT NULL COMMENT '上传人用户ID',
    `expire_time`  DATETIME     NOT NULL COMMENT '任务过期时间（超时后可清理）',
    `create_time`  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time`  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `create_by`    BIGINT                DEFAULT NULL COMMENT '创建人ID',
    `update_by`    BIGINT                DEFAULT NULL COMMENT '更新人ID',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_upload_task_upload_id` (`upload_id`),
    KEY `idx_upload_task_resume` (`kb_id`, `file_md5`, `uploader_id`, `status`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_general_ci COMMENT ='分片上传任务表';

SET FOREIGN_KEY_CHECKS = 1;
