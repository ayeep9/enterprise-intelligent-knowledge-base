-- ===================================================================
-- 20. 【P2-20】审计日志业务维度筛选：冗余列 kb_id / doc_id + 联合索引
--
-- 【背景】
--   P2-14 的操作审计只记录了 target_id / target_name（"被操作对象"）与前后快照，
--   筛选维度仅有操作人 / 模块 / 操作类型 / 时间范围。要定位"某个知识库都发生过什么"、
--   "某个文档被谁删了"，只能靠 target_id 猜或翻快照 JSON，效率很低。
--   本脚本为审计表补两个业务维度冗余列，并建立联合索引支撑"知识库 + 文档 + 时间"的组合筛选。
--
-- 【为什么用冗余列而不是联表查询】
--   审计表是"只写不改不删"的流水表，且它记录的操作对象可能**已被物理删除**
--   （回收站永久删除、文档物理清理）——联表查询到那时 JOIN 不出任何行，
--   历史审计记录会"失去归属"。冗余列把当时的归属固化下来，与快照白名单同一思路。
--
-- 【与任务描述的两处差异（如实说明）】
--   1) 表名：任务写的是 operation_audit，本项目实际表名是 sys_operation_audit_log（P2-14 建表）；
--   2) 索引列：任务写的是 (kb_id, doc_id, create_time)，本表没有 create_time，
--      "记录产生时间"列是 operate_time（P2-14 建表命名），因此索引按
--      idx_audit_kb_doc(kb_id, doc_id, operate_time) 建立，语义与任务要求一致。
--
-- 【幂等性】每步先查 information_schema 再执行（与 db/05、db/06、db/07 同一范式）：
--   * 存量库可重复执行，第二次执行全部走 'DO 0' 空语句；
--   * 全新建库（db/16-operation-audit.sql 的建表语句已同步包含这两列与索引）自动跳过。
--
-- 【兼容性】两列均可为 NULL，存量历史记录保持 NULL：
--   查询时"未输入筛选条件"不会附加该条件，因此历史记录不会被错误过滤掉。
--
-- 【回滚】见文件末尾 ROLLBACK 段落。
--
-- 执行：mysql --default-character-set=utf8mb4 -h 127.0.0.1 -u <user> kb_db < db/20-audit-subject-columns.sql
-- ===================================================================

-- -------------------------------------------------------------------
-- 1) 新增冗余列：kb_id（所属知识库）
-- -------------------------------------------------------------------
SET @col_exists := (SELECT COUNT(*) FROM information_schema.COLUMNS
                    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sys_operation_audit_log'
                      AND COLUMN_NAME = 'kb_id');
SET @ddl := IF(@col_exists = 0,
    'ALTER TABLE `sys_operation_audit_log` ADD COLUMN `kb_id` BIGINT DEFAULT NULL COMMENT ''所属知识库ID（冗余，便于按知识库筛选；无法提取时为 NULL）'' AFTER `target_name`',
    'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- -------------------------------------------------------------------
-- 2) 新增冗余列：doc_id（所属文档）
-- -------------------------------------------------------------------
SET @col_exists := (SELECT COUNT(*) FROM information_schema.COLUMNS
                    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sys_operation_audit_log'
                      AND COLUMN_NAME = 'doc_id');
SET @ddl := IF(@col_exists = 0,
    'ALTER TABLE `sys_operation_audit_log` ADD COLUMN `doc_id` BIGINT DEFAULT NULL COMMENT ''所属文档ID（冗余，便于按文档筛选；无法提取时为 NULL）'' AFTER `kb_id`',
    'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- -------------------------------------------------------------------
-- 3) 新增联合索引：支撑 (知识库 + 文档 + 时间) 的组合筛选
--    说明：kb_id/doc_id 的前缀特性使该索引同时可服务
--      * 仅按 kb_id 筛选、* 按 kb_id + doc_id 筛选、* 按 kb_id + doc_id + 时间区间筛选。
-- -------------------------------------------------------------------
SET @idx_exists := (SELECT COUNT(DISTINCT INDEX_NAME) FROM information_schema.STATISTICS
                    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sys_operation_audit_log'
                      AND INDEX_NAME = 'idx_audit_kb_doc');
SET @ddl := IF(@idx_exists = 0,
    'ALTER TABLE `sys_operation_audit_log` ADD KEY `idx_audit_kb_doc` (`kb_id`, `doc_id`, `operate_time`)',
    'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- -------------------------------------------------------------------
-- 4) 自检：应看到 kb_id / doc_id 两列，以及 idx_audit_kb_doc(kb_id, doc_id, operate_time)
-- -------------------------------------------------------------------
SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_COMMENT
  FROM information_schema.COLUMNS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sys_operation_audit_log'
   AND COLUMN_NAME IN ('kb_id', 'doc_id')
 ORDER BY ORDINAL_POSITION;

SELECT INDEX_NAME, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) AS columns_in_index, NON_UNIQUE
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sys_operation_audit_log'
   AND INDEX_NAME = 'idx_audit_kb_doc'
 GROUP BY INDEX_NAME, NON_UNIQUE;

-- 存量数据分布（应全部为 NULL：新列还没有被历史数据回填，也不需要回填）
SELECT COUNT(1) AS total_rows,
       SUM(CASE WHEN kb_id IS NULL THEN 1 ELSE 0 END) AS kb_id_null_rows,
       SUM(CASE WHEN doc_id IS NULL THEN 1 ELSE 0 END) AS doc_id_null_rows
  FROM `sys_operation_audit_log`;

-- ===================================================================
-- ROLLBACK（回滚脚本：按需执行，执行后审计表回到 P2-14 的结构）
-- ===================================================================
-- SET @ddl := 'ALTER TABLE `sys_operation_audit_log` DROP INDEX `idx_audit_kb_doc`';
-- PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;
-- SET @ddl := 'ALTER TABLE `sys_operation_audit_log` DROP COLUMN `doc_id`';
-- PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;
-- SET @ddl := 'ALTER TABLE `sys_operation_audit_log` DROP COLUMN `kb_id`';
-- PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;
-- （回滚会丢失已采集的业务维度信息，仅用于确认问题时的临时操作）
