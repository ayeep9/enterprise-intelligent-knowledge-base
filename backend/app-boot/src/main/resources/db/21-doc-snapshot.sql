-- ===================================================================
-- 21. 【P2-21】文档历史版本快照：kb_doc_snapshot 表 + 权限码
--
-- 【背景】
--   当前 kb_document 只保存"最新版本"（文件名 + 对象存储里的文件 + 切片），
--   文档被覆盖/改名后看不到历史内容，也无法回到上一版。本脚本建立**基础版本快照**能力：
--   每次文档内容/标题更新成功后追加一条快照，可按版本查看与回滚。
--
-- 【范围】
--   * 只存"完整文档文本"，**不存向量**；回滚也不动向量库（题目明确要求）；
--   * 不做分支版本，同一 doc_id 版本号单调自增（唯一索引兜底）；
--   * 不新增/不修改任何业务表，只新增一张快照表与三个权限码。
--
-- 【与任务描述的两处差异（如实说明）】
--   1) doc_content 用 MEDIUMTEXT 而非 TEXT：TEXT 上限 64KB，一份完整文档文本很容易超过
--      （既有的 kb_chunk.content 正因为这个原因用了 MEDIUMTEXT），因此按同口径取 MEDIUMTEXT；
--   2) create_by 按题目要求为 VARCHAR(64)，存**操作人用户名**（项目其他表是 BIGINT 用户ID）。
--      这样快照列表可以直接展示"操作人"，无需联表；代价是与 sys_user.id 没有外键关联，
--      列表页按用户名展示，不参与按用户ID的统计。
--
-- 【幂等性】
--   * 建表用 CREATE TABLE IF NOT EXISTS；
--   * 权限/授权用 NOT EXISTS 守护，可重复执行（与 db/15、db/16、db/18、db/19 同一范式）。
--
-- 【回滚】见文件末尾 ROLLBACK 段落。
--
-- 执行：mysql --default-character-set=utf8mb4 -h 127.0.0.1 -u <user> kb_db < db/21-doc-snapshot.sql
-- ===================================================================

-- -------------------------------------------------------------------
-- 1) 快照表
-- -------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `kb_doc_snapshot` (
    `id`           BIGINT       NOT NULL COMMENT '主键（雪花ID）',
    `doc_id`       BIGINT       NOT NULL COMMENT '关联文档ID（kb_document.id）',
    `kb_id`        BIGINT       NOT NULL COMMENT '所属知识库ID（冗余，权限下推与展示用）',
    `version`      INT          NOT NULL COMMENT '版本号：同一 doc_id 内自增，从 1 开始',
    `doc_title`    VARCHAR(255)          DEFAULT NULL COMMENT '快照时点的文档标题（kb_document.file_name）',
    `doc_content`  MEDIUMTEXT            DEFAULT NULL COMMENT '快照时点的完整文档文本（由切片按序拼接；不存向量）',
    `chunk_count`  INT          NOT NULL DEFAULT 0 COMMENT '快照时点的切片数量',
    `create_by`    VARCHAR(64)           DEFAULT NULL COMMENT '操作人用户名（按需求为 varchar）',
    `create_time`  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `remark`       VARCHAR(255)          DEFAULT NULL COMMENT '备注（如"更新标题""回滚自 v2"）',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_doc_version` (`doc_id`, `version`),
    KEY `idx_snapshot_kb_time` (`kb_id`, `create_time`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '文档历史版本快照（只增不改不删）';

-- -------------------------------------------------------------------
-- 2) 权限码（复用既有 RBAC：sys_permission + sys_role_permission）
--    doc:update            文档内容/标题更新
--    doc:snapshot:list     历史版本查看（列表 + 详情）
--    doc:snapshot:restore  历史版本回滚
--    授予 ROLE_ADMIN(1) 与 ROLE_KB_MANAGER(2)：与既有的 doc:upload / doc:delete / doc:parse
--    授权范围保持一致（能删文档的角色，也应该能查看与回滚它自己的历史版本）。
-- -------------------------------------------------------------------
INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 72, 'doc:update', '文档内容/标题更新', 'API', 3, NULL, NULL, 5, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'doc:update');

INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 73, 'doc:snapshot:list', '文档历史版本查看', 'API', 3, NULL, NULL, 6, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'doc:snapshot:list');

INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
SELECT 74, 'doc:snapshot:restore', '文档历史版本回滚', 'API', 3, NULL, NULL, 7, 1
WHERE NOT EXISTS (SELECT 1 FROM `sys_permission` WHERE `perm_code` = 'doc:snapshot:restore');

-- 授予 ROLE_ADMIN(1)
INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 72, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'doc:update'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 73, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'doc:snapshot:list'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 74, 1, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'doc:snapshot:restore'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 1 AND rp.`permission_id` = p.`id`);

-- 授予 ROLE_KB_MANAGER(2)
INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 75, 2, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'doc:update'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 2 AND rp.`permission_id` = p.`id`);

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 76, 2, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'doc:snapshot:list'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 2 AND rp.`permission_id` = p.`id`);

INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
SELECT 77, 2, p.`id` FROM `sys_permission` p
WHERE p.`perm_code` = 'doc:snapshot:restore'
  AND NOT EXISTS (SELECT 1 FROM `sys_role_permission` rp WHERE rp.`role_id` = 2 AND rp.`permission_id` = p.`id`);

-- -------------------------------------------------------------------
-- 3) 自检：表结构 + 权限授权
-- -------------------------------------------------------------------
SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE
  FROM information_schema.COLUMNS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_doc_snapshot'
 ORDER BY ORDINAL_POSITION;

SELECT INDEX_NAME, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) AS columns_in_index, NON_UNIQUE
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_doc_snapshot'
 GROUP BY INDEX_NAME, NON_UNIQUE
 ORDER BY INDEX_NAME;

SELECT p.`perm_code` AS perm_code,
       GROUP_CONCAT(rp.`role_id` ORDER BY rp.`role_id`) AS granted_role_ids
  FROM `sys_permission` p
  LEFT JOIN `sys_role_permission` rp ON rp.`permission_id` = p.`id`
 WHERE p.`perm_code` IN ('doc:update', 'doc:snapshot:list', 'doc:snapshot:restore')
 GROUP BY p.`perm_code`
 ORDER BY p.`perm_code`;

-- ===================================================================
-- ROLLBACK（回滚脚本：按需执行）
-- ===================================================================
-- DELETE FROM `sys_role_permission` WHERE `permission_id` IN
--   (SELECT `id` FROM `sys_permission` WHERE `perm_code` IN ('doc:update','doc:snapshot:list','doc:snapshot:restore'));
-- DELETE FROM `sys_permission` WHERE `perm_code` IN ('doc:update','doc:snapshot:list','doc:snapshot:restore');
-- DROP TABLE IF EXISTS `kb_doc_snapshot`;
-- （回滚会丢失全部历史版本，属于不可逆操作，请确认后再执行）
