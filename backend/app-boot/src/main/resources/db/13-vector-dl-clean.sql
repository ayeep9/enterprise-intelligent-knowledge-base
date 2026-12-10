-- 【P2-11】向量死信自动清理：清理日志表 + 权限码迁移（存量库，幂等）
--
-- 作用：
--   1) 新建 kb_vector_dl_clean_log（每次清理任务的执行记录：时间、删除统计、状态、错误信息）；
--   2) 新增权限码 vector:dl:clean（死信清理管理），仅授予 ROLE_ADMIN（role_id = 1）。
-- 特性：幂等（CREATE TABLE IF NOT EXISTS + 存在性判断）；文件末尾附回滚语句。
--
-- 执行：mysql --default-character-set=utf8mb4 -h 127.0.0.1 -u <user> kb_db < db/13-vector-dl-clean.sql

CREATE TABLE IF NOT EXISTS `kb_vector_dl_clean_log` (
    `id`                BIGINT   NOT NULL COMMENT '主键（雪花ID）',
    `trigger_type`      VARCHAR(16) NOT NULL COMMENT '触发方式：SCHEDULED=定时，MANUAL=手动',
    `status`            VARCHAR(16) NOT NULL COMMENT '执行状态：COMPLETED=完成，FAILED=异常终止',
    `deleted_success`   INT      NOT NULL DEFAULT 0 COMMENT '清理的成功死信条数（status=1 到期）',
    `deleted_archived`  INT      NOT NULL DEFAULT 0 COMMENT '清理的归档死信条数（status=2 到期）',
    `kept_failed`       INT      NOT NULL DEFAULT 0 COMMENT '保留的失败/归档死信条数（最近 N 条）',
    `candidate_total`   INT      NOT NULL DEFAULT 0 COMMENT '本轮识别出的可清理候选总数（用于判断是否被上限截断）',
    `truncated`         TINYINT  NOT NULL DEFAULT 0 COMMENT '是否因单次上限被截断：0=否，1=是',
    `started_at`        DATETIME NOT NULL COMMENT '开始时间',
    `finished_at`       DATETIME DEFAULT NULL COMMENT '结束时间',
    `duration_ms`       BIGINT   DEFAULT NULL COMMENT '耗时（毫秒）',
    `error_msg`         VARCHAR(1024) DEFAULT NULL COMMENT '异常信息（执行异常终止时记录）',
    `create_time`       DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '记录写入时间',
    PRIMARY KEY (`id`),
    KEY `idx_clean_started_at` (`started_at`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '向量死信清理执行日志';

-- 权限码：死信清理管理（顶级权限，parent_id = 0）
INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 55, 'vector:dl:clean', '向量死信清理管理', 'API', 0, NULL, NULL, 4, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'vector:dl:clean');

-- 仅授予 ROLE_ADMIN（role_id = 1）
INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 55, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'vector:dl:clean'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp
                  WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

-- 自检
SELECT (SELECT COUNT(1) FROM information_schema.TABLES
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_vector_dl_clean_log') AS clean_log_table_ready,
       (SELECT GROUP_CONCAT(rp.`role_id` ORDER BY rp.`role_id`)
        FROM `sys_permission` p LEFT JOIN `sys_role_permission` rp ON rp.`permission_id` = p.`id`
        WHERE p.`perm_code` = 'vector:dl:clean')                                    AS granted_role_ids;

-- 回滚（如需撤销，取消注释执行）：
-- DROP TABLE IF EXISTS `kb_vector_dl_clean_log`;
-- DELETE FROM `sys_role_permission` WHERE `permission_id` = (SELECT `id` FROM `sys_permission` WHERE `perm_code` = 'vector:dl:clean');
-- DELETE FROM `sys_permission` WHERE `perm_code` = 'vector:dl:clean';
