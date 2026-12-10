-- ===================================================================
-- 企业智能知识库系统 - 阶段2 建表脚本
-- 数据库：kb_db（MySQL 8.0 / InnoDB / utf8mb4）
--
-- 设计约定：
--   1. 主键统一 BIGINT，由 MyBatis-Plus 雪花算法生成（ASSIGN_ID），故不使用 AUTO_INCREMENT
--   2. 审计字段统一：create_time / update_time / create_by / update_by
--   3. 逻辑删除统一：deleted（0 正常 / 1 已删除），由 MyBatis-Plus @TableLogic 自动追加条件
--   4. 权限模型：用户 - 角色 - 权限（RBAC）+ 知识库成员（kb_member，主体可以是用户或角色）
--   5. 所有表、字段均带 COMMENT，便于后续维护与文档生成
--
-- 执行方式：
--   mysql -ukb -p kb_db < 01-schema.sql
-- ===================================================================

SET NAMES utf8mb4;
SET FOREIGN_KEY_CHECKS = 0;

-- -------------------------------------------------------------------
-- 1. 系统用户表
-- -------------------------------------------------------------------
DROP TABLE IF EXISTS `sys_user`;
CREATE TABLE `sys_user`
(
    `id`              BIGINT       NOT NULL COMMENT '主键（雪花ID）',
    `username`        VARCHAR(64)  NOT NULL COMMENT '登录名，全局唯一',
    `password`        VARCHAR(100) NOT NULL COMMENT 'BCrypt 密码哈希（不可逆，不存明文）',
    `nickname`        VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '昵称/姓名',
    `email`           VARCHAR(128)          DEFAULT NULL COMMENT '邮箱',
    `phone`           VARCHAR(20)           DEFAULT NULL COMMENT '手机号',
    `avatar`          VARCHAR(255)          DEFAULT NULL COMMENT '头像地址',
    `status`          TINYINT      NOT NULL DEFAULT 1 COMMENT '账号状态：1=启用，0=停用',
    `last_login_time` DATETIME              DEFAULT NULL COMMENT '最近一次登录时间',
    `remark`          VARCHAR(255)          DEFAULT NULL COMMENT '备注',
    `create_time`     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time`     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `create_by`       BIGINT                DEFAULT NULL COMMENT '创建人ID',
    `update_by`       BIGINT                DEFAULT NULL COMMENT '更新人ID',
    `deleted`         TINYINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除：0=正常，1=已删除',
    `delete_time`     DATETIME(3)           DEFAULT NULL COMMENT '逻辑删除时间：NULL=未删除',
    `alive_username`  VARCHAR(64)  GENERATED ALWAYS AS (IF(`deleted` = 0, `username`, NULL)) STORED COMMENT '存活行登录名：已删除为 NULL，供唯一索引只约束存活行',
    PRIMARY KEY (`id`),
    -- 只约束存活行：已删除行 alive_username 为 NULL（唯一索引不约束 NULL），
    -- 于是"删除用户后重建同名"不再冲突，而存活用户的登录名仍然全局唯一
    UNIQUE KEY `uk_sys_user_alive_username` (`alive_username`),
    KEY `idx_sys_user_status` (`status`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_general_ci COMMENT ='系统用户表';

-- -------------------------------------------------------------------
-- 2. 角色表
-- -------------------------------------------------------------------
DROP TABLE IF EXISTS `sys_role`;
CREATE TABLE `sys_role`
(
    `id`          BIGINT      NOT NULL COMMENT '主键（雪花ID）',
    `role_code`   VARCHAR(64) NOT NULL COMMENT '角色编码，如 ROLE_ADMIN（全局唯一）',
    `role_name`   VARCHAR(64) NOT NULL COMMENT '角色名称',
    `description` VARCHAR(255)         DEFAULT NULL COMMENT '角色描述',
    `sort`        INT         NOT NULL DEFAULT 0 COMMENT '排序值，越小越靠前',
    `status`      TINYINT     NOT NULL DEFAULT 1 COMMENT '状态：1=启用，0=停用',
    `create_time` DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time` DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `create_by`   BIGINT               DEFAULT NULL COMMENT '创建人ID',
    `update_by`   BIGINT               DEFAULT NULL COMMENT '更新人ID',
    `deleted`     TINYINT     NOT NULL DEFAULT 0 COMMENT '逻辑删除：0=正常，1=已删除',
    `delete_time` DATETIME(3)          DEFAULT NULL COMMENT '逻辑删除时间：NULL=未删除',
    `alive_role_code` VARCHAR(64) GENERATED ALWAYS AS (IF(`deleted` = 0, `role_code`, NULL)) STORED COMMENT '存活行角色编码：已删除为 NULL，供唯一索引只约束存活行',
    PRIMARY KEY (`id`),
    -- 只约束存活行：已删除角色编码为 NULL，可保留多条历史角色记录
    UNIQUE KEY `uk_sys_role_alive_code` (`alive_role_code`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_general_ci COMMENT ='角色表';

-- -------------------------------------------------------------------
-- 3. 权限表（菜单 + 按钮 + 接口权限点，树形结构）
-- -------------------------------------------------------------------
DROP TABLE IF EXISTS `sys_permission`;
CREATE TABLE `sys_permission`
(
    `id`          BIGINT      NOT NULL COMMENT '主键（雪花ID）',
    `perm_code`   VARCHAR(64) NOT NULL COMMENT '权限编码，如 kb:create（全局唯一）',
    `perm_name`   VARCHAR(64) NOT NULL COMMENT '权限名称',
    `type`        VARCHAR(16) NOT NULL DEFAULT 'API' COMMENT '类型：MENU=菜单，BUTTON=按钮，API=接口',
    `parent_id`   BIGINT      NOT NULL DEFAULT 0 COMMENT '父权限ID，0 表示顶级',
    `path`        VARCHAR(128)         DEFAULT NULL COMMENT '前端路由地址（type=MENU 时使用）',
    `icon`        VARCHAR(64)          DEFAULT NULL COMMENT '菜单图标',
    `sort`        INT         NOT NULL DEFAULT 0 COMMENT '排序值',
    `status`      TINYINT     NOT NULL DEFAULT 1 COMMENT '状态：1=启用，0=停用',
    `create_time` DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time` DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `create_by`   BIGINT               DEFAULT NULL COMMENT '创建人ID',
    `update_by`   BIGINT               DEFAULT NULL COMMENT '更新人ID',
    `deleted`     TINYINT     NOT NULL DEFAULT 0 COMMENT '逻辑删除：0=正常，1=已删除',
    `delete_time` DATETIME(3)          DEFAULT NULL COMMENT '逻辑删除时间：NULL=未删除',
    `alive_perm_code` VARCHAR(64) GENERATED ALWAYS AS (IF(`deleted` = 0, `perm_code`, NULL)) STORED COMMENT '存活行权限编码：已删除为 NULL，供唯一索引只约束存活行',
    PRIMARY KEY (`id`),
    -- 只约束存活行：已删除权限编码为 NULL，可保留多条历史权限记录
    UNIQUE KEY `uk_sys_permission_alive_code` (`alive_perm_code`),
    KEY `idx_sys_permission_parent` (`parent_id`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_general_ci COMMENT ='权限表（菜单/按钮/接口）';

-- -------------------------------------------------------------------
-- 4. 用户-角色关联表
-- -------------------------------------------------------------------
DROP TABLE IF EXISTS `sys_user_role`;
CREATE TABLE `sys_user_role`
(
    `id`          BIGINT   NOT NULL COMMENT '主键（雪花ID）',
    `user_id`     BIGINT   NOT NULL COMMENT '用户ID',
    `role_id`     BIGINT   NOT NULL COMMENT '角色ID',
    `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `create_by`   BIGINT            DEFAULT NULL COMMENT '创建人ID',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_sys_user_role` (`user_id`, `role_id`),
    KEY `idx_sys_user_role_role` (`role_id`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_general_ci COMMENT ='用户-角色关联表';

-- -------------------------------------------------------------------
-- 5. 角色-权限关联表
-- -------------------------------------------------------------------
DROP TABLE IF EXISTS `sys_role_permission`;
CREATE TABLE `sys_role_permission`
(
    `id`            BIGINT   NOT NULL COMMENT '主键（雪花ID）',
    `role_id`       BIGINT   NOT NULL COMMENT '角色ID',
    `permission_id` BIGINT   NOT NULL COMMENT '权限ID',
    `create_time`   DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `create_by`     BIGINT            DEFAULT NULL COMMENT '创建人ID',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_sys_role_permission` (`role_id`, `permission_id`),
    KEY `idx_sys_role_permission_perm` (`permission_id`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_general_ci COMMENT ='角色-权限关联表';

-- -------------------------------------------------------------------
-- 6. 知识库表
-- -------------------------------------------------------------------
DROP TABLE IF EXISTS `kb_knowledge_base`;
CREATE TABLE `kb_knowledge_base`
(
    `id`          BIGINT       NOT NULL COMMENT '主键（雪花ID）',
    `name`        VARCHAR(128) NOT NULL COMMENT '知识库名称',
    `description` VARCHAR(500)          DEFAULT NULL COMMENT '知识库描述',
    `cover`       VARCHAR(255)          DEFAULT NULL COMMENT '封面图地址',
    `owner_id`    BIGINT       NOT NULL COMMENT '所有者用户ID',
    `visibility`  TINYINT      NOT NULL DEFAULT 0 COMMENT '可见性：0=私有（仅成员可见），1=公开（全员可读）',
    `doc_count`   INT          NOT NULL DEFAULT 0 COMMENT '文档数量（冗余计数，便于列表展示）',
    `chunk_count` INT          NOT NULL DEFAULT 0 COMMENT '切片数量（冗余计数）',
    `status`      TINYINT      NOT NULL DEFAULT 1 COMMENT '状态：1=正常，0=停用',
    -- 【P2-23】知识库级快照策略（存量库由 db/23-kb-snapshot-setting.sql 补齐）
    `snapshot_max_count`   INT     DEFAULT NULL COMMENT '单文档最大快照数，NULL 使用全局配置',
    `snapshot_retain_days` INT     DEFAULT NULL COMMENT '快照保留天数，NULL 使用全局配置',
    `snapshot_enabled`     TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否开启文档快照，1开启 0关闭',
    `create_time` DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time` DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `create_by`   BIGINT                DEFAULT NULL COMMENT '创建人ID',
    `update_by`   BIGINT                DEFAULT NULL COMMENT '更新人ID',
    `deleted`     TINYINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除：0=正常，1=已删除',
    `delete_time` DATETIME(3)           DEFAULT NULL COMMENT '逻辑删除时间：NULL=未删除',
    `alive_name`  VARCHAR(128) GENERATED ALWAYS AS (IF(`deleted` = 0, `name`, NULL)) STORED COMMENT '存活行名称：已删除为 NULL，供唯一索引只约束存活行',
    PRIMARY KEY (`id`),
    -- 只约束"存活行"：已删除行 alive_name 为 NULL，MySQL 唯一索引不约束 NULL，
    -- 因此同名历史记录可以无限保留，"删除后重建同名"不再撞唯一键
    UNIQUE KEY `uk_kb_owner_alive_name` (`owner_id`, `alive_name`),
    KEY `idx_kb_owner` (`owner_id`),
    -- 【P2-23】快照开关索引：清理任务据此快速筛选"关闭快照"的知识库
    KEY `idx_kb_snapshot_setting` (`snapshot_enabled`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_general_ci COMMENT ='知识库表';

-- -------------------------------------------------------------------
-- 7. 知识库成员表（RBAC 与知识库的桥梁）
--    主体可以是「用户」或「角色」：给角色授权后，角色下所有用户自动获得权限
--    perm 为读写级别，检索时据此换算出可见 kb_id 列表，下推为 Milvus 标量过滤条件
-- -------------------------------------------------------------------
DROP TABLE IF EXISTS `kb_member`;
CREATE TABLE `kb_member`
(
    `id`           BIGINT      NOT NULL COMMENT '主键（雪花ID）',
    `kb_id`        BIGINT      NOT NULL COMMENT '知识库ID',
    `subject_type` VARCHAR(16) NOT NULL COMMENT '主体类型：USER=用户，ROLE=角色',
    `subject_id`   BIGINT      NOT NULL COMMENT '主体ID（用户ID或角色ID）',
    `perm`         VARCHAR(16) NOT NULL DEFAULT 'READ' COMMENT '权限级别：READ=只读，WRITE=可写，ADMIN=管理',
    `create_time`  DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `create_by`    BIGINT               DEFAULT NULL COMMENT '创建人ID',
    `update_time`  DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `update_by`    BIGINT               DEFAULT NULL COMMENT '更新人ID',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_kb_member_subject` (`kb_id`, `subject_type`, `subject_id`),
    KEY `idx_kb_member_subject` (`subject_type`, `subject_id`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_general_ci COMMENT ='知识库成员权限表';

-- -------------------------------------------------------------------
-- 8. 知识库计数巡检异常记录表（P2-09）
--    仅记录"真实存活行数 / 数据库 doc_count / Redis 计数"偏差超阈值的知识库；
--    只增不改，作为偏差历史与告警证据；巡检本身不修改任何计数数据。
-- -------------------------------------------------------------------
CREATE TABLE `kb_count_inspect_record`
(
    `id`            BIGINT   NOT NULL COMMENT '主键（雪花ID）',
    `kb_id`         BIGINT   NOT NULL COMMENT '知识库ID',
    `alive_count`   BIGINT   NOT NULL COMMENT '真实存活文档行数（kb_document 基准）',
    `db_count`      BIGINT   NOT NULL COMMENT '巡检时的数据库 doc_count',
    `redis_count`   BIGINT            DEFAULT NULL COMMENT '巡检时的 Redis 计数；NULL 表示键不存在或 Redis 不可用',
    `max_deviation` BIGINT   NOT NULL COMMENT '最大偏差绝对值（与阈值比较）',
    `inspect_time`  DATETIME NOT NULL COMMENT '巡检发生时间',
    `create_time`   DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '记录写入时间',
    PRIMARY KEY (`id`),
    KEY `idx_kb_inspect_time` (`kb_id`, `inspect_time`),
    KEY `idx_inspect_time` (`inspect_time`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_general_ci COMMENT ='知识库计数巡检异常记录（只增不改）';

-- -------------------------------------------------------------------
-- 9. 向量死信清理执行日志表（P2-11）
--    每次清理任务（定时/手动）写一条：删除统计、候选数、是否截断、状态与错误信息。
-- -------------------------------------------------------------------
CREATE TABLE `kb_vector_dl_clean_log`
(
    `id`               BIGINT        NOT NULL COMMENT '主键（雪花ID）',
    `trigger_type`     VARCHAR(16)   NOT NULL COMMENT '触发方式：SCHEDULED=定时，MANUAL=手动',
    `status`           VARCHAR(16)   NOT NULL COMMENT '执行状态：COMPLETED=完成，FAILED=异常终止',
    `deleted_success`  INT           NOT NULL DEFAULT 0 COMMENT '清理的成功死信条数（status=1 到期）',
    `deleted_archived` INT           NOT NULL DEFAULT 0 COMMENT '清理的归档死信条数（status=2 到期）',
    `kept_failed`      INT           NOT NULL DEFAULT 0 COMMENT '保留的失败/归档死信条数（最近 N 条）',
    `candidate_total`  INT           NOT NULL DEFAULT 0 COMMENT '本轮识别出的可清理候选总数',
    `truncated`        TINYINT       NOT NULL DEFAULT 0 COMMENT '是否因单次上限被截断：0=否，1=是',
    `started_at`       DATETIME      NOT NULL COMMENT '开始时间',
    `finished_at`      DATETIME               DEFAULT NULL COMMENT '结束时间',
    `duration_ms`      BIGINT                 DEFAULT NULL COMMENT '耗时（毫秒）',
    `error_msg`        VARCHAR(1024)          DEFAULT NULL COMMENT '异常信息',
    `create_time`      DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '记录写入时间',
    PRIMARY KEY (`id`),
    KEY `idx_clean_started_at` (`started_at`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_general_ci COMMENT ='向量死信清理执行日志';

SET FOREIGN_KEY_CHECKS = 1;
