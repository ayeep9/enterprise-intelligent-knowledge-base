-- 【P2-09】知识库计数巡检：异常记录表 + 权限码迁移（存量库，幂等）
--
-- 作用：
--   1) 新建 kb_count_inspect_record（巡检发现的计数偏差记录，只增不改）；
--   2) 新增权限码 kb:count:inspect（知识库计数巡检），仅授予 ROLE_ADMIN（role_id = 1）。
-- 特性：幂等（CREATE TABLE IF NOT EXISTS + 存在性判断）；文件末尾附回滚语句。
--
-- 执行：mysql --default-character-set=utf8mb4 -h 127.0.0.1 -u <user> kb_db < db/11-kb-count-inspect.sql

CREATE TABLE IF NOT EXISTS `kb_count_inspect_record` (
    `id`             BIGINT       NOT NULL COMMENT '主键（雪花ID）',
    `kb_id`          BIGINT       NOT NULL COMMENT '知识库ID',
    `alive_count`    BIGINT       NOT NULL COMMENT '真实存活文档行数（kb_document 基准）',
    `db_count`       BIGINT       NOT NULL COMMENT '巡检时的数据库 doc_count',
    `redis_count`    BIGINT       DEFAULT NULL COMMENT '巡检时的 Redis 计数；NULL 表示键不存在或 Redis 不可用',
    `max_deviation`  BIGINT       NOT NULL COMMENT '最大偏差绝对值（与阈值比较）',
    `inspect_time`   DATETIME     NOT NULL COMMENT '巡检发生时间',
    `create_time`    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '记录写入时间',
    PRIMARY KEY (`id`),
    KEY `idx_kb_inspect_time` (`kb_id`, `inspect_time`),
    KEY `idx_inspect_time` (`inspect_time`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '知识库计数巡检异常记录（只增不改）';

-- 权限码：知识库计数巡检（顶级权限，parent_id = 0）
INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 53, 'kb:count:inspect', '知识库计数巡检', 'API', 0, NULL, NULL, 4, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'kb:count:inspect');

-- 仅授予 ROLE_ADMIN（role_id = 1）
INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 53, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'kb:count:inspect'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp
                  WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

-- 自检：确认表与权限就绪，且权限只授予管理员
SELECT (SELECT COUNT(1) FROM information_schema.TABLES
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_count_inspect_record')  AS inspect_table_ready,
       (SELECT GROUP_CONCAT(rp.`role_id` ORDER BY rp.`role_id`)
        FROM `sys_permission` p LEFT JOIN `sys_role_permission` rp ON rp.`permission_id` = p.`id`
        WHERE p.`perm_code` = 'kb:count:inspect')                                 AS granted_role_ids;

-- 回滚（如需撤销，取消注释执行）：
-- DROP TABLE IF EXISTS `kb_count_inspect_record`;
-- DELETE FROM `sys_role_permission` WHERE `permission_id` = (SELECT `id` FROM `sys_permission` WHERE `perm_code` = 'kb:count:inspect');
-- DELETE FROM `sys_permission` WHERE `perm_code` = 'kb:count:inspect';
