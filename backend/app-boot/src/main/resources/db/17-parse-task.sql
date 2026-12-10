-- ===================================================================
-- 17. 【P2-16】文档解析任务调度与失败重试优化：任务表 + 死信表 + 权限码
--
-- 【背景】
--   上传文档后的解析任务此前由本地线程池直接执行（POST /parse 提交 +
--   DocumentParseRecoveryService 看门狗兜底），没有统一的任务态与队列：
--     * 看不到"排队 / 运行 / 失败 / 超时 / 死信"的任务明细；
--     * 重试策略只有 Redis 里的尝试计数，没有退避、没有次数上限的可配置化；
--     * 高并发上传时任务只能堆在线程池里，进程一重启队列就整体丢失。
--   本脚本建立两张表，把"任务态"与"死信"落成可查询、可重试、可审计的持久化数据：
--     kb_document_parse_task  文档解析任务（排队/运行/成功/可重试失败/超时/死信）
--     kb_document_parse_dl    解析死信（超过最大重试次数后归档，等待人工处理）
--
-- 【职责边界】
--   本模块只负责【文档解析】这一段流程：任务成功 = 解析完成（切片落库）。
--   向量化仍由既有异步流程（向量化线程池 + kb_vector_delete_dl）负责，二者不重叠。
--
-- 【幂等性】
--   CREATE TABLE IF NOT EXISTS + NOT EXISTS 守护权限插入；存量库可重复执行，
--   全新建库（docker-entrypoint-initdb.d 按文件名顺序执行）自动跳过重复数据。
--
-- 【回滚】
--   DROP TABLE IF EXISTS `kb_document_parse_task`;
--   DROP TABLE IF EXISTS `kb_document_parse_dl`;
--   DELETE FROM `sys_role_permission` WHERE `permission_id` IN
--     (SELECT `id` FROM `sys_permission` WHERE `perm_code` LIKE 'parse:%');
--   DELETE FROM `sys_permission` WHERE `perm_code` LIKE 'parse:%';
--
-- 执行：mysql --default-character-set=utf8mb4 -h 127.0.0.1 -u <user> kb_db < db/17-parse-task.sql
-- ===================================================================

-- -------------------------------------------------------------------
-- 1) 文档解析任务表
--    task_status：0排队 1运行 2成功 3可重试失败 4超时 5死信
--    唯一键 uk_parse_task_doc：一文档仅允许一条活跃任务 —— 天然的幂等保障，
--    重复上传/重复入队都只会命中同一行，不会产生"同一文档被调度两次"。
-- -------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `kb_document_parse_task` (
    `id`                BIGINT       NOT NULL COMMENT '主键（雪花ID）',
    `doc_id`            BIGINT       NOT NULL COMMENT '文档ID',
    `kb_id`             BIGINT                DEFAULT NULL COMMENT '知识库ID（冗余，便于按库排查）',
    `task_status`       TINYINT      NOT NULL DEFAULT 0 COMMENT '任务状态：0排队 1运行 2成功 3可重试失败 4超时 5死信',
    `retry_count`       INT          NOT NULL DEFAULT 0 COMMENT '当前已重试次数',
    `max_retry`         INT          NOT NULL DEFAULT 3 COMMENT '最大重试次数（入队时快照配置，改配置不影响存量任务）',
    `next_execute_time` DATETIME              DEFAULT NULL COMMENT '下次调度执行时间（退避）',
    `error_msg`         VARCHAR(512)          DEFAULT NULL COMMENT '最近一次失败原因（摘要）',
    `error_stack`       TEXT                  DEFAULT NULL COMMENT '最近一次失败堆栈（完整现场）',
    `started_at`        DATETIME              DEFAULT NULL COMMENT '本次执行开始时间',
    `finished_at`       DATETIME              DEFAULT NULL COMMENT '本次执行结束时间',
    `duration_ms`       BIGINT                DEFAULT NULL COMMENT '本次执行耗时（毫秒）',
    `create_time`       DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time`       DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_parse_task_doc` (`doc_id`),
    KEY `idx_status_next` (`task_status`, `next_execute_time`),
    KEY `idx_kb` (`kb_id`),
    KEY `idx_create` (`create_time`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '文档解析任务（P2-16 调度器）';

-- -------------------------------------------------------------------
-- 2) 解析死信表
--    达到 max_retry 仍失败的任务在这里归档：不再自动重试，只能人工重试。
--    唯一键 uk_parse_dl_doc：同一文档同时只保留一条死信，重置重试时删除该行，
--    避免"点一次重试多一条死信"的重复堆积。
-- -------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `kb_document_parse_dl` (
    `id`          BIGINT       NOT NULL COMMENT '主键（雪花ID）',
    `task_id`     BIGINT                DEFAULT NULL COMMENT '原任务ID',
    `doc_id`      BIGINT       NOT NULL COMMENT '文档ID',
    `kb_id`       BIGINT                DEFAULT NULL COMMENT '知识库ID（冗余，便于按库排查）',
    `retry_count` INT          NOT NULL DEFAULT 0 COMMENT '进入死信时已重试次数',
    `max_retry`   INT          NOT NULL DEFAULT 3 COMMENT '进入死信时的最大重试次数',
    `error_msg`   VARCHAR(512)          DEFAULT NULL COMMENT '失败原因（含重试次数说明）',
    `error_stack` TEXT                  DEFAULT NULL COMMENT '失败堆栈（完整现场）',
    `create_time` DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time` DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_parse_dl_doc` (`doc_id`),
    KEY `idx_create` (`create_time`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '文档解析死信（P2-16，人工重试出口）';

-- -------------------------------------------------------------------
-- 3) 权限码（仅授予 ROLE_ADMIN，role_id = 1）
--    parse:task:list  查询解析任务（列表/详情）
--    parse:task:retry 手动重试普通任务
--    parse:dl:list    查询解析死信（列表/详情）
--    parse:dl:retry   手动重试死信任务
--    本项目的 authorities 只由权限码构成（不带 ROLE_ 前缀），因此"仅管理员"
--    必须落在权限码上：四个权限码都不授予 ROLE_KB_MANAGER / ROLE_KB_VIEWER。
-- -------------------------------------------------------------------
INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 66, 'parse:task:list', '解析任务查询', 'API', 0, NULL, NULL, 13, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'parse:task:list');

INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 67, 'parse:task:retry', '解析任务手动重试', 'API', 0, NULL, NULL, 14, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'parse:task:retry');

INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 68, 'parse:dl:list', '解析死信查询', 'API', 0, NULL, NULL, 15, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'parse:dl:list');

INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 69, 'parse:dl:retry', '解析死信手动重试', 'API', 0, NULL, NULL, 16, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'parse:dl:retry');

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 66, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'parse:task:list'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 67, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'parse:task:retry'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 68, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'parse:dl:list'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 69, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'parse:dl:retry'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

-- -------------------------------------------------------------------
-- 4) 自检：应看到两张表就绪、四个权限码，且每个权限码只授予 role_id = 1
-- -------------------------------------------------------------------
SELECT (SELECT COUNT(1) FROM information_schema.TABLES
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_document_parse_task')  AS parse_task_table_ready,
       (SELECT COUNT(1) FROM information_schema.TABLES
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_document_parse_dl')    AS parse_dl_table_ready,
       (SELECT GROUP_CONCAT(p.`perm_code` ORDER BY p.`perm_code`)
        FROM `sys_permission` p WHERE p.`perm_code` LIKE 'parse:%')                 AS parse_perms;

SELECT p.`perm_code`, rp.`role_id`
  FROM `sys_permission` p
  LEFT JOIN `sys_role_permission` rp ON rp.`permission_id` = p.`id`
 WHERE p.`perm_code` LIKE 'parse:%'
 ORDER BY p.`perm_code`, rp.`role_id`;
