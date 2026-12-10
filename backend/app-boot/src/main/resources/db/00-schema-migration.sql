-- ===================================================================
-- 00. 【E-05】版本化迁移记录表
--
-- 为什么单独一个脚本：
--   后端启动迁移器（SchemaMigrationRunner）与 MySQL 首次初始化目录都会用到这张表。
--   放在 00 号保证它永远第一个被执行，后续脚本的执行记录才有落点。
--
-- 版本约定：
--   本文档目录下的脚本名 `NN-*.sql` 的 NN 即为版本号（01..33 → V0001..V0033）。
--   MySQL 初始化目录只在"数据卷为空"时执行一次；之后的增量脚本全部由后端启动
--   迁移器按版本顺序补齐（见 com.enterprise.kb.migration.SchemaMigrationRunner）。
-- ===================================================================
CREATE TABLE IF NOT EXISTS `kb_schema_migration` (
    `version`      INT          NOT NULL COMMENT '脚本版本号（文件名数字前缀）',
    `script_name`  VARCHAR(200) NOT NULL COMMENT '脚本文件名',
    `executed_at`  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '执行时间',
    `success`      TINYINT      NOT NULL DEFAULT 1 COMMENT '1=成功 0=失败（失败会阻断启动）',
    `note`         VARCHAR(500) NULL COMMENT '备注：cost=xx ms / baseline-adopt / 失败原因',
    PRIMARY KEY (`version`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='E-05 版本化数据库迁移记录';
