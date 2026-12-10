-- 【P2-14】系统操作审计日志：建表 + 权限码迁移（存量库，幂等）
--
-- 作用：
--   1) 新建 sys_operation_audit_log（谁、何时、从哪里、对什么对象、做了什么、前后快照、结果）；
--   2) 新增权限码 audit:log:list / audit:log:export，仅授予 ROLE_ADMIN（role_id = 1）。
-- 特性：幂等（CREATE TABLE IF NOT EXISTS + 存在性判断）；附回滚语句。
-- 说明：本表**只写不改不删**（不提供任何修改/物理删除接口），保证审计记录不可篡改。
--
-- 执行：mysql --default-character-set=utf8mb4 -h 127.0.0.1 -u <user> kb_db < db/16-operation-audit.sql

CREATE TABLE IF NOT EXISTS `sys_operation_audit_log` (
    `id`              BIGINT        NOT NULL COMMENT '主键（雪花ID）',
    `operator_id`     BIGINT                 DEFAULT NULL COMMENT '操作人ID',
    `operator_name`   VARCHAR(64)            DEFAULT NULL COMMENT '操作人名称（用户名/昵称）',
    `operate_time`    DATETIME(3)   NOT NULL COMMENT '操作时间',
    `operate_ip`      VARCHAR(64)            DEFAULT NULL COMMENT '操作IP',
    `user_agent`      VARCHAR(512)           DEFAULT NULL COMMENT '请求 UA',
    `module`          VARCHAR(64)   NOT NULL COMMENT '模块名称（KB / DOCUMENT / DEAD_LETTER / RECYCLE / TASK）',
    `action`          VARCHAR(64)   NOT NULL COMMENT '操作类型（CREATE / UPDATE / DELETE / RESTORE / PURGE / RETRY / ...）',
    `target_id`       BIGINT                 DEFAULT NULL COMMENT '业务对象ID',
    `target_name`     VARCHAR(255)           DEFAULT NULL COMMENT '业务对象名称',
    -- 【P2-20】业务维度冗余列（存量库由 db/20-audit-subject-columns.sql 补齐）
    `kb_id`           BIGINT                 DEFAULT NULL COMMENT '所属知识库ID（冗余，便于按知识库筛选；无法提取时为 NULL）',
    `doc_id`          BIGINT                 DEFAULT NULL COMMENT '所属文档ID（冗余，便于按文档筛选；无法提取时为 NULL）',
    `before_snapshot` TEXT                   DEFAULT NULL COMMENT '操作前快照（JSON，超长截断）',
    `after_snapshot`  TEXT                   DEFAULT NULL COMMENT '操作后快照（JSON，超长截断）',
    `result`          VARCHAR(16)   NOT NULL COMMENT '操作结果：SUCCESS / FAIL',
    `error_msg`       VARCHAR(1024)          DEFAULT NULL COMMENT '错误信息（含异常类型与消息）',
    `duration_ms`     BIGINT                 DEFAULT NULL COMMENT '耗时（毫秒）',
    PRIMARY KEY (`id`),
    KEY `idx_audit_operate_time` (`operate_time`),
    KEY `idx_audit_operator` (`operator_id`, `operate_time`),
    KEY `idx_audit_module_action` (`module`, `action`),
    -- 【P2-20】业务维度组合筛选索引（kb_id 前缀可单独服务"仅按知识库筛选"）
    KEY `idx_audit_kb_doc` (`kb_id`, `doc_id`, `operate_time`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '系统操作审计日志（只写不改不删）';

INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 62, 'audit:log:list', '审计日志查看', 'API', 0, NULL, NULL, 11, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'audit:log:list');

INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 63, 'audit:log:export', '审计日志导出', 'API', 0, NULL, NULL, 12, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'audit:log:export');

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 62, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'audit:log:list'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 63, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'audit:log:export'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

SELECT (SELECT COUNT(1) FROM information_schema.TABLES
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sys_operation_audit_log') AS audit_table_ready,
       (SELECT GROUP_CONCAT(p.`perm_code` ORDER BY p.`perm_code`)
        FROM `sys_permission` p WHERE p.`perm_code` LIKE 'audit:log:%')            AS audit_perms;

-- 回滚（如需撤销，取消注释执行）：
-- DROP TABLE IF EXISTS `sys_operation_audit_log`;
-- DELETE FROM `sys_role_permission` WHERE `permission_id` IN (SELECT `id` FROM `sys_permission` WHERE `perm_code` LIKE 'audit:log:%');
-- DELETE FROM `sys_permission` WHERE `perm_code` LIKE 'audit:log:%';
