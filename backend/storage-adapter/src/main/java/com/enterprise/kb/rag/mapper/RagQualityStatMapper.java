package com.enterprise.kb.rag.mapper;

import com.enterprise.kb.rag.dto.RagQualityFailStatVO;
import com.enterprise.kb.rag.dto.RagQualityKbStatVO;
import com.enterprise.kb.rag.dto.RagQualityOverviewVO;
import com.enterprise.kb.rag.dto.RagQualityTrendVO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 【P3-10】检索质量统计 Mapper（<b>只读</b>）。
 *
 * <p><b>性能与安全约定（每一条 SQL 都遵守）</b>：</p>
 * <ul>
 *     <li><b>时间范围是必填参数</b>：{@code startTime}/{@code endTime} 均非空，且不做 {@code <if>} 包裹——
 *         从签名上杜绝"无时间条件全表聚合"（服务层保证最多 90 天）；</li>
 *     <li><b>不使用 {@code SELECT *}</b>：只取聚合结果与必要列，避免把大字段（query_text、
 *         chunk_summary）读进内存；</li>
 *     <li><b>聚合下推到数据库</b>：{@code COUNT/SUM/GROUP BY} 全部在 SQL 内完成，
 *         绝不做"查出明细再由 Java 统计"；</li>
 *     <li><b>单次往返</b>：总览（历史 + 反馈）与按日趋势（历史 UNION 反馈）都用一条 SQL 算完，
 *         避免多次查询之间的数据不一致与额外网络往返；</li>
 *     <li><b>知识库范围下推</b>：非管理员的知识库范围作为 SQL 条件传入，
 *         不依赖"查回来再过滤"。</li>
 * </ul>
 *
 * <p><b>时间字段口径</b>：反馈一律按<b>其所属检索历史的时间</b>（{@code h2.create_time}）归属区间，
 * 而不是反馈自身的提交时间——质量看板评估的是"这段时间里的检索表现如何"，
 * 因此窗口内检索、事后补评价的反馈也应计入该窗口的点赞率。</p>
 *
 * @author 企业智能知识库项目组
 */
@Mapper
@Repository
public interface RagQualityStatMapper {

    /**
     * 总览：一次算出检索量/成功率与点赞点踩（历史、反馈各一个派生表后 CROSS JOIN）。
     *
     * @param startTime 统计起始（含）
     * @param endTime   统计结束（含）
     * @param kbIdsJson 知识库范围 JSON 数组字符串（{@code null}=全量，管理员）
     * @return 总览（派生比例字段由服务层计算）
     */
    @Select("""
            <script>
            SELECT COALESCE(h.total_count, 0)         AS totalCount,
                   COALESCE(h.success_count, 0)       AS validCount,
                   COALESCE(h.partial_fail_count, 0)  AS partialFailCount,
                   COALESCE(h.fail_count, 0)          AS failCount,
                   COALESCE(f.like_count, 0)          AS likeCount,
                   COALESCE(f.dislike_count, 0)       AS dislikeCount
              FROM (
                    SELECT COUNT(1)                                   AS total_count,
                           COALESCE(SUM(hh.status = 'success'), 0)      AS success_count,
                           COALESCE(SUM(hh.status = 'partial_fail'), 0) AS partial_fail_count,
                           COALESCE(SUM(hh.status = 'fail'), 0)         AS fail_count
                      FROM kb_rag_query_history hh
                     WHERE hh.create_time &gt;= #{startTime}
                       AND hh.create_time &lt;= #{endTime}
                    <if test="kbIdsJson != null">
                       AND hh.kb_ids IS NOT NULL
                       AND JSON_VALID(hh.kb_ids)
                       AND JSON_TYPE(hh.kb_ids) = 'ARRAY'
                       AND JSON_OVERLAPS(hh.kb_ids, CAST(#{kbIdsJson} AS JSON))
                    </if>
                   ) h
              CROSS JOIN (
                    SELECT COALESCE(SUM(f.feedback_type = 'like'), 0)    AS like_count,
                           COALESCE(SUM(f.feedback_type = 'dislike'), 0) AS dislike_count
                      FROM kb_rag_query_feedback f
                      JOIN kb_rag_query_history h2 ON h2.id = f.query_history_id
                     WHERE h2.create_time &gt;= #{startTime}
                       AND h2.create_time &lt;= #{endTime}
                    <if test="kbIdsJson != null">
                       AND h2.kb_ids IS NOT NULL
                       AND JSON_VALID(h2.kb_ids)
                       AND JSON_TYPE(h2.kb_ids) = 'ARRAY'
                       AND JSON_OVERLAPS(h2.kb_ids, CAST(#{kbIdsJson} AS JSON))
                    </if>
                   ) f
            </script>
            """)
    RagQualityOverviewVO selectOverview(@Param("startTime") LocalDateTime startTime,
                                        @Param("endTime") LocalDateTime endTime,
                                        @Param("kbIdsJson") String kbIdsJson);

    /**
     * 按日趋势：历史与反馈 {@code UNION ALL} 后外层 {@code GROUP BY} 日期，一次查完。
     *
     * @param startTime 统计起始（含）
     * @param endTime   统计结束（含）
     * @param kbIdsJson 知识库范围 JSON 数组字符串（{@code null}=全量）
     * @return 每日数据点（日期升序）
     */
    @Select("""
            <script>
            SELECT t.stat_date                AS statDate,
                   COALESCE(SUM(t.total_count), 0)   AS totalCount,
                   COALESCE(SUM(t.valid_count), 0)   AS validCount,
                   COALESCE(SUM(t.like_count), 0)    AS likeCount,
                   COALESCE(SUM(t.dislike_count), 0) AS dislikeCount
              FROM (
                    SELECT DATE_FORMAT(hh.create_time, '%Y-%m-%d') AS stat_date,
                           COUNT(1)                                AS total_count,
                           COALESCE(SUM(hh.status = 'success'), 0) AS valid_count,
                           0                                       AS like_count,
                           0                                       AS dislike_count
                      FROM kb_rag_query_history hh
                     WHERE hh.create_time &gt;= #{startTime}
                       AND hh.create_time &lt;= #{endTime}
                    <if test="kbIdsJson != null">
                       AND hh.kb_ids IS NOT NULL
                       AND JSON_VALID(hh.kb_ids)
                       AND JSON_TYPE(hh.kb_ids) = 'ARRAY'
                       AND JSON_OVERLAPS(hh.kb_ids, CAST(#{kbIdsJson} AS JSON))
                    </if>
                     GROUP BY DATE_FORMAT(hh.create_time, '%Y-%m-%d')
                    UNION ALL
                    SELECT DATE_FORMAT(h2.create_time, '%Y-%m-%d')         AS stat_date,
                           0                                               AS total_count,
                           0                                               AS valid_count,
                           COALESCE(SUM(f.feedback_type = 'like'), 0)      AS like_count,
                           COALESCE(SUM(f.feedback_type = 'dislike'), 0)   AS dislike_count
                      FROM kb_rag_query_feedback f
                      JOIN kb_rag_query_history h2 ON h2.id = f.query_history_id
                     WHERE h2.create_time &gt;= #{startTime}
                       AND h2.create_time &lt;= #{endTime}
                    <if test="kbIdsJson != null">
                       AND h2.kb_ids IS NOT NULL
                       AND JSON_VALID(h2.kb_ids)
                       AND JSON_TYPE(h2.kb_ids) = 'ARRAY'
                       AND JSON_OVERLAPS(h2.kb_ids, CAST(#{kbIdsJson} AS JSON))
                    </if>
                     GROUP BY DATE_FORMAT(h2.create_time, '%Y-%m-%d')
                   ) t
             GROUP BY t.stat_date
             ORDER BY t.stat_date ASC
            </script>
            """)
    List<RagQualityTrendVO> selectTrendByDay(@Param("startTime") LocalDateTime startTime,
                                             @Param("endTime") LocalDateTime endTime,
                                             @Param("kbIdsJson") String kbIdsJson);

    /**
     * 按知识库维度统计：{@code JSON_TABLE} 把 {@code kb_ids} 数组炸开后按库聚合，
     * 并联表带出知识库名称。
     *
     * @param startTime 统计起始（含）
     * @param endTime   统计结束（含）
     * @param kbIds     知识库范围（{@code null}=全量）；非空时下推为 {@code jt.kb_id IN (...)}
     * @return 各知识库统计（检索量倒序）
     */
    @Select("""
            <script>
            SELECT t.kb_id                        AS kbId,
                   COALESCE(k.name, CONCAT('知识库 ', t.kb_id)) AS kbName,
                   COALESCE(SUM(t.total_count), 0)   AS totalCount,
                   COALESCE(SUM(t.like_count), 0)    AS likeCount,
                   COALESCE(SUM(t.dislike_count), 0) AS dislikeCount
              FROM (
                    SELECT jt.kb_id AS kb_id,
                           1        AS total_count,
                           0        AS like_count,
                           0        AS dislike_count
                      FROM kb_rag_query_history hh
                      JOIN JSON_TABLE(hh.kb_ids, '$[*]' COLUMNS (kb_id BIGINT PATH '$')) jt
                     WHERE hh.create_time &gt;= #{startTime}
                       AND hh.create_time &lt;= #{endTime}
                       AND hh.kb_ids IS NOT NULL
                       AND JSON_VALID(hh.kb_ids)
                       AND JSON_TYPE(hh.kb_ids) = 'ARRAY'
                    <if test="kbIds != null">
                       AND jt.kb_id IN
                       <foreach collection="kbIds" item="item" open="(" separator="," close=")">#{item}</foreach>
                    </if>
                    UNION ALL
                    SELECT jt2.kb_id AS kb_id,
                           0         AS total_count,
                           (f.feedback_type = 'like')    AS like_count,
                           (f.feedback_type = 'dislike') AS dislike_count
                      FROM kb_rag_query_feedback f
                      JOIN kb_rag_query_history h2 ON h2.id = f.query_history_id
                      JOIN JSON_TABLE(h2.kb_ids, '$[*]' COLUMNS (kb_id BIGINT PATH '$')) jt2
                     WHERE h2.create_time &gt;= #{startTime}
                       AND h2.create_time &lt;= #{endTime}
                       AND h2.kb_ids IS NOT NULL
                       AND JSON_VALID(h2.kb_ids)
                       AND JSON_TYPE(h2.kb_ids) = 'ARRAY'
                    <if test="kbIds != null">
                       AND jt2.kb_id IN
                       <foreach collection="kbIds" item="item" open="(" separator="," close=")">#{item}</foreach>
                    </if>
                   ) t
              LEFT JOIN kb_knowledge_base k ON k.id = t.kb_id AND k.deleted = 0
             GROUP BY t.kb_id, k.name
             ORDER BY totalCount DESC, t.kb_id ASC
            </script>
            """)
    List<RagQualityKbStatVO> selectKbStat(@Param("startTime") LocalDateTime startTime,
                                          @Param("endTime") LocalDateTime endTime,
                                          @Param("kbIds") List<Long> kbIds);

    /**
     * 检索状态分布（失败统计）。
     *
     * @param startTime 统计起始（含）
     * @param endTime   统计结束（含）
     * @param kbIdsJson 知识库范围 JSON 数组字符串（{@code null}=全量）
     * @return 状态分布（比例字段由服务层计算）
     */
    @Select("""
            <script>
            SELECT COUNT(1)                                   AS totalCount,
                   COALESCE(SUM(hh.status = 'success'), 0)      AS successCount,
                   COALESCE(SUM(hh.status = 'partial_fail'), 0) AS partialFailCount,
                   COALESCE(SUM(hh.status = 'fail'), 0)         AS failCount
              FROM kb_rag_query_history hh
             WHERE hh.create_time &gt;= #{startTime}
               AND hh.create_time &lt;= #{endTime}
            <if test="kbIdsJson != null">
               AND hh.kb_ids IS NOT NULL
               AND JSON_VALID(hh.kb_ids)
               AND JSON_TYPE(hh.kb_ids) = 'ARRAY'
               AND JSON_OVERLAPS(hh.kb_ids, CAST(#{kbIdsJson} AS JSON))
            </if>
            </script>
            """)
    RagQualityFailStatVO selectFailStat(@Param("startTime") LocalDateTime startTime,
                                        @Param("endTime") LocalDateTime endTime,
                                        @Param("kbIdsJson") String kbIdsJson);
}
