package com.enterprise.kb.monitor.mapper;

import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * 【P2-18】监控统计只读查询 Mapper。
 *
 * <p><b>为什么单独一个 Mapper 而不是复用各业务 Mapper</b>：统计是"跨表聚合 + 只读"的口径，
 * 塞进业务 Mapper 会把"写业务"和"读报表"两种关注点混在一起；
 * 单独一个只读 Mapper 也便于日后整体下沉到报表库/数仓。</p>
 *
 * <p><b>为什么返回 {@code Map<String, Object>}</b>：聚合结果是"一行多列"的扁平结构，
 * 用实体承载需要为每个报表定义一个类，收益很低；这里统一用别名（snake_case）取值，
 * 由 Service 侧做空值/类型归一（见 {@code MonitorStatSupport}）。</p>
 *
 * <p><b>时间范围参数一律用 {@code (#{x} IS NULL OR col >= #{x})}</b>：
 * 一个 SQL 同时支持"不限范围"与"指定范围"，避免 {@code <script>} 动态 SQL
 * 带来的可读性下降与 SQL 注入面扩大。</p>
 *
 * <p><b>全部为只读 SELECT</b>：不新增表、不写任何数据、不影响任何业务写入路径。</p>
 *
 * @author 企业智能知识库项目组
 */
public interface MonitorStatMapper {

    // ==================================================================
    // 1) 知识库 / 文档
    // ==================================================================

    /**
     * 知识库汇总（存活口径 + 24h 新增/删除）。
     *
     * @param since 24h 窗口起点
     * @return total / enabled / disabled / doc_counter_total / created_last_24h / deleted_last_24h
     */
    @Select("""
            SELECT SUM(CASE WHEN deleted = 0 THEN 1 ELSE 0 END)                        AS total,
                   SUM(CASE WHEN deleted = 0 AND status = 1 THEN 1 ELSE 0 END)         AS enabled,
                   SUM(CASE WHEN deleted = 0 AND status = 0 THEN 1 ELSE 0 END)         AS disabled,
                   SUM(CASE WHEN deleted = 0 THEN doc_count ELSE 0 END)                AS doc_counter_total,
                   SUM(CASE WHEN deleted = 0 AND create_time >= #{since} THEN 1 ELSE 0 END) AS created_last_24h,
                   SUM(CASE WHEN deleted = 1 AND delete_time >= #{since} THEN 1 ELSE 0 END) AS deleted_last_24h
              FROM kb_knowledge_base
            """)
    Map<String, Object> selectKnowledgeBaseSummary(@Param("since") LocalDateTime since);

    /**
     * 存活文档真实行数（计数口径的"真值"，与知识库 doc_count 之和可直接比对偏差）。
     *
     * @return alive_total
     */
    @Select("SELECT COUNT(*) AS alive_total FROM kb_document WHERE deleted = 0")
    Map<String, Object> selectAliveDocumentCount();

    // ==================================================================
    // 2) 文档解析任务（P2-16）
    // ==================================================================

    /**
     * 解析任务当前状态分布。
     *
     * @return queued / running / success_total / retryable_total / timeout_total / dead_total
     */
    @Select("""
            SELECT SUM(CASE WHEN task_status = 0 THEN 1 ELSE 0 END) AS queued,
                   SUM(CASE WHEN task_status = 1 THEN 1 ELSE 0 END) AS running,
                   SUM(CASE WHEN task_status = 2 THEN 1 ELSE 0 END) AS success_total,
                   SUM(CASE WHEN task_status = 3 THEN 1 ELSE 0 END) AS retryable_total,
                   SUM(CASE WHEN task_status = 4 THEN 1 ELSE 0 END) AS timeout_total,
                   SUM(CASE WHEN task_status = 5 THEN 1 ELSE 0 END) AS dead_total
              FROM kb_document_parse_task
            """)
    Map<String, Object> selectParseTaskDistribution();

    /**
     * 解析任务的近 24h 终态样本与整体耗时。
     *
     * @param since 24h 窗口起点
     * @return success_24h / retryable_24h / timeout_24h / dead_24h /
     *         avg_duration_ms / max_duration_ms / retry_count_total
     */
    @Select("""
            SELECT SUM(CASE WHEN task_status = 2 AND finished_at >= #{since} THEN 1 ELSE 0 END) AS success_24h,
                   SUM(CASE WHEN task_status = 3 AND finished_at >= #{since} THEN 1 ELSE 0 END) AS retryable_24h,
                   SUM(CASE WHEN task_status = 4 AND finished_at >= #{since} THEN 1 ELSE 0 END) AS timeout_24h,
                   SUM(CASE WHEN task_status = 5 AND finished_at >= #{since} THEN 1 ELSE 0 END) AS dead_24h,
                   AVG(CASE WHEN duration_ms IS NOT NULL THEN duration_ms END)                  AS avg_duration_ms,
                   MAX(duration_ms)                                                             AS max_duration_ms,
                   SUM(retry_count)                                                             AS retry_count_total
              FROM kb_document_parse_task
            """)
    Map<String, Object> selectParseTaskRecent(@Param("since") LocalDateTime since);

    /**
     * 解析任务按创建时间范围的细分统计。
     *
     * @param start 起始时间（可空）
     * @param end   结束时间（可空）
     * @return queued / running / success / retryable_failed / timeout / dead /
     *         avg_duration_ms / max_duration_ms / retry_count_total
     */
    @Select("""
            SELECT SUM(CASE WHEN task_status = 0 THEN 1 ELSE 0 END) AS queued,
                   SUM(CASE WHEN task_status = 1 THEN 1 ELSE 0 END) AS running,
                   SUM(CASE WHEN task_status = 2 THEN 1 ELSE 0 END) AS success,
                   SUM(CASE WHEN task_status = 3 THEN 1 ELSE 0 END) AS retryable_failed,
                   SUM(CASE WHEN task_status = 4 THEN 1 ELSE 0 END) AS timeout,
                   SUM(CASE WHEN task_status = 5 THEN 1 ELSE 0 END) AS dead,
                   AVG(CASE WHEN duration_ms IS NOT NULL THEN duration_ms END) AS avg_duration_ms,
                   MAX(duration_ms)                                            AS max_duration_ms,
                   SUM(retry_count)                                            AS retry_count_total
              FROM kb_document_parse_task
             WHERE (#{start} IS NULL OR create_time >= #{start})
               AND (#{end} IS NULL OR create_time <= #{end})
            """)
    Map<String, Object> selectParseStatByRange(@Param("start") LocalDateTime start,
                                               @Param("end") LocalDateTime end);

    // ==================================================================
    // 3) 向量删除死信（P2-01 / P2-03）
    // ==================================================================

    /**
     * 向量删除死信的当前状态分布与 24h 补偿样本。
     *
     * @param since 24h 窗口起点
     * @return pending / success_total / archived / success_24h / failed_24h /
     *         oldest_pending_time / oldest_pending_minutes
     */
    @Select("""
            SELECT SUM(CASE WHEN status = 0 THEN 1 ELSE 0 END) AS pending,
                   SUM(CASE WHEN status = 1 THEN 1 ELSE 0 END) AS success_total,
                   SUM(CASE WHEN status = 2 THEN 1 ELSE 0 END) AS archived,
                   SUM(CASE WHEN status = 1 AND update_time >= #{since} THEN 1 ELSE 0 END) AS success_24h,
                   SUM(CASE WHEN status IN (0, 2) AND update_time >= #{since} THEN 1 ELSE 0 END) AS failed_24h,
                   MIN(CASE WHEN status = 0 THEN create_time END) AS oldest_pending_time,
                   TIMESTAMPDIFF(MINUTE, MIN(CASE WHEN status = 0 THEN create_time END), NOW())
                       AS oldest_pending_minutes
              FROM kb_vector_delete_dl
            """)
    Map<String, Object> selectVectorDeadLetterSummary(@Param("since") LocalDateTime since);

    /**
     * 向量删除死信按创建时间范围的细分统计。
     *
     * @param start 起始时间（可空）
     * @param end   结束时间（可空）
     * @return total / pending / success / archived / avg_retry_count / max_retry_count / oldest_pending_time
     */
    @Select("""
            SELECT COUNT(*) AS total,
                   SUM(CASE WHEN status = 0 THEN 1 ELSE 0 END) AS pending,
                   SUM(CASE WHEN status = 1 THEN 1 ELSE 0 END) AS success,
                   SUM(CASE WHEN status = 2 THEN 1 ELSE 0 END) AS archived,
                   AVG(retry_count) AS avg_retry_count,
                   MAX(retry_count) AS max_retry_count,
                   MIN(CASE WHEN status = 0 THEN create_time END) AS oldest_pending_time
              FROM kb_vector_delete_dl
             WHERE (#{start} IS NULL OR create_time >= #{start})
               AND (#{end} IS NULL OR create_time <= #{end})
            """)
    Map<String, Object> selectDeadLetterStatByRange(@Param("start") LocalDateTime start,
                                                    @Param("end") LocalDateTime end);

    // ==================================================================
    // 4) 计数巡检（P2-09）
    // ==================================================================

    /**
     * 计数巡检偏差记录汇总。
     *
     * <p>该表只记录"发现偏差"的巡检，无偏差的巡检不留痕，因此
     * {@code last_inspect_time} 的语义是"最近一次发现偏差的巡检时间"（口径已在看板 DTO 中注明）。</p>
     *
     * @param since 24h 窗口起点
     * @return last_inspect_time / record_total / distinct_kb_total / deviation_kb_24h / record_24h
     */
    @Select("""
            SELECT MAX(inspect_time) AS last_inspect_time,
                   COUNT(*)          AS record_total,
                   COUNT(DISTINCT kb_id) AS distinct_kb_total,
                   COUNT(DISTINCT CASE WHEN inspect_time >= #{since} THEN kb_id END) AS deviation_kb_24h,
                   SUM(CASE WHEN inspect_time >= #{since} THEN 1 ELSE 0 END) AS record_24h
              FROM kb_count_inspect_record
            """)
    Map<String, Object> selectCountInspectSummary(@Param("since") LocalDateTime since);

    // ==================================================================
    // 5) 审计日志（P2-14）
    // ==================================================================

    /**
     * 审计日志 24h 汇总。
     *
     * @param since 24h 窗口起点
     * @return operation_total_24h / failure_total_24h / distinct_operator_24h
     */
    @Select("""
            SELECT COUNT(*) AS operation_total_24h,
                   SUM(CASE WHEN result = 'FAIL' THEN 1 ELSE 0 END) AS failure_total_24h,
                   COUNT(DISTINCT operator_id) AS distinct_operator_24h
              FROM sys_operation_audit_log
             WHERE operate_time >= #{since}
            """)
    Map<String, Object> selectAuditSummary(@Param("since") LocalDateTime since);

    /**
     * 累计偏差修复次数。
     *
     * <p>项目按"不新增表"约束不落修复流水，因此以审计表里
     * <b>成功的计数重算调用次数</b>作为"累计偏差修复次数"的可审计口径
     * （重算接口自 P2-14 起已埋点 {@code TASK/COUNT_RECALC} 与 {@code TASK/COUNT_RECALC_ALL}）。</p>
     *
     * @return fix_count
     */
    @Select("""
            SELECT COUNT(*) AS fix_count
              FROM sys_operation_audit_log
             WHERE module = 'TASK'
               AND action IN ('COUNT_RECALC', 'COUNT_RECALC_ALL')
               AND result = 'SUCCESS'
            """)
    Map<String, Object> selectDeviationFixCount();
}
