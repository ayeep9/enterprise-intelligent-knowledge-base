package com.enterprise.kb.rag.mapper;

import com.enterprise.kb.rag.dto.RagQueryExportItemVO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 【P3-15】检索历史导出/管理端查询 Mapper（<b>只读</b>）。
 *
 * <p><b>为什么不复用 {@code KbRagQueryHistoryMapper}</b>：P3-08 的那两个方法只按
 * "用户 + 单知识库 + 时间"过滤，而导出要支持"多知识库任一命中 + 反馈类型 + 慢查询阈值"，
 * 参数集完全不同；硬加参数会让 P3-08 的历史接口被连带改造（违反"原有代码只读不修改"）。</p>
 *
 * <p><b>索引</b>：时间范围条件始终存在（Service 保证非空），命中
 * {@code idx_rag_history_create_time}；带 {@code userId} 时命中
 * {@code idx_rag_history_user_time(user_id, create_time)}。标签/反馈/慢查询都是
 * 时间窗内的残余过滤，不新增索引（表结构红线）。</p>
 *
 * <p><b>为什么 {@code kb_ids} 一律带 {@code JSON_VALID} + {@code JSON_TYPE='ARRAY'} 守护</b>：
 * 存量脏数据（非法 JSON / 标量）不应让导出接口 500，与 P3-10/P3-12 口径一致。</p>
 *
 * @author 企业智能知识库项目组
 */
@Mapper
@Repository
public interface RagQueryExportMapper {

    /**
     * 分页查询（创建时间倒序）。
     *
     * @param startTime        创建时间起（必填）
     * @param endTime          创建时间止（必填）
     * @param userId           用户ID（空=不限）
     * @param kbIdsJson        知识库ID JSON 数组（空=不限）
     * @param scopeKbIdsJson   可访问知识库ID JSON 数组（空=不限；管理员为 null）
     * @param feedbackType     反馈类型（like/dislike，空=不限）
     * @param slowThresholdMs  慢查询阈值（空=不筛慢查询）
     * @param offset           偏移量
     * @param limit            条数
     * @return 行列表
     */
    @Select("""
            <script>
            SELECT h.id, h.user_id AS userId, h.kb_ids AS kbIdsJson, h.query_text AS queryText,
                   h.top_k AS topK, h.min_score AS minScore, h.search_mode AS searchMode,
                   h.elapsed_ms AS elapsedMs, h.status, h.chunk_count AS chunkCount,
                   h.chunk_summary AS chunkSummary, h.create_time AS createTime,
                   f.feedback_type AS feedbackType, f.feedback_comment AS feedbackComment
              FROM kb_rag_query_history h
              LEFT JOIN kb_rag_query_feedback f
                     ON f.query_history_id = h.id AND f.user_id = h.user_id
             WHERE h.create_time &gt;= #{startTime}
               AND h.create_time &lt;= #{endTime}
               AND h.kb_ids IS NOT NULL
               AND JSON_VALID(h.kb_ids)
               AND JSON_TYPE(h.kb_ids) = 'ARRAY'
               <if test="userId != null">AND h.user_id = #{userId}</if>
               <if test="kbIdsJson != null">AND JSON_OVERLAPS(h.kb_ids, CAST(#{kbIdsJson} AS JSON))</if>
               <if test="scopeKbIdsJson != null">AND JSON_OVERLAPS(h.kb_ids, CAST(#{scopeKbIdsJson} AS JSON))</if>
               <if test="feedbackType != null">AND f.feedback_type = #{feedbackType}</if>
               <if test="slowThresholdMs != null">AND h.elapsed_ms &gt; #{slowThresholdMs}</if>
             ORDER BY h.create_time DESC, h.id DESC
             LIMIT #{offset}, #{limit}
            </script>
            """)
    List<RagQueryExportItemVO> selectPage(@Param("startTime") LocalDateTime startTime,
                                          @Param("endTime") LocalDateTime endTime,
                                          @Param("userId") Long userId,
                                          @Param("kbIdsJson") String kbIdsJson,
                                          @Param("scopeKbIdsJson") String scopeKbIdsJson,
                                          @Param("feedbackType") String feedbackType,
                                          @Param("slowThresholdMs") Long slowThresholdMs,
                                          @Param("offset") long offset,
                                          @Param("limit") long limit);

    /**
     * 统计条数（筛选条件与 {@link #selectPage} 完全一致）。
     *
     * @param startTime        创建时间起（必填）
     * @param endTime          创建时间止（必填）
     * @param userId           用户ID（空=不限）
     * @param kbIdsJson        知识库ID JSON 数组（空=不限）
     * @param scopeKbIdsJson   可访问知识库ID JSON 数组（空=不限）
     * @param feedbackType     反馈类型（空=不限）
     * @param slowThresholdMs  慢查询阈值（空=不筛慢查询）
     * @return 条数
     */
    @Select("""
            <script>
            SELECT COUNT(1)
              FROM kb_rag_query_history h
              LEFT JOIN kb_rag_query_feedback f
                     ON f.query_history_id = h.id AND f.user_id = h.user_id
             WHERE h.create_time &gt;= #{startTime}
               AND h.create_time &lt;= #{endTime}
               AND h.kb_ids IS NOT NULL
               AND JSON_VALID(h.kb_ids)
               AND JSON_TYPE(h.kb_ids) = 'ARRAY'
               <if test="userId != null">AND h.user_id = #{userId}</if>
               <if test="kbIdsJson != null">AND JSON_OVERLAPS(h.kb_ids, CAST(#{kbIdsJson} AS JSON))</if>
               <if test="scopeKbIdsJson != null">AND JSON_OVERLAPS(h.kb_ids, CAST(#{scopeKbIdsJson} AS JSON))</if>
               <if test="feedbackType != null">AND f.feedback_type = #{feedbackType}</if>
               <if test="slowThresholdMs != null">AND h.elapsed_ms &gt; #{slowThresholdMs}</if>
            </script>
            """)
    long countPage(@Param("startTime") LocalDateTime startTime,
                   @Param("endTime") LocalDateTime endTime,
                   @Param("userId") Long userId,
                   @Param("kbIdsJson") String kbIdsJson,
                   @Param("scopeKbIdsJson") String scopeKbIdsJson,
                   @Param("feedbackType") String feedbackType,
                   @Param("slowThresholdMs") Long slowThresholdMs);

    /**
     * 导出取数（条件与分页一致，多取 1 条用于"超上限"判定，<b>不做静默截断</b>）。
     *
     * @param startTime        创建时间起（必填）
     * @param endTime          创建时间止（必填）
     * @param userId           用户ID（空=不限）
     * @param kbIdsJson        知识库ID JSON 数组（空=不限）
     * @param scopeKbIdsJson   可访问知识库ID JSON 数组（空=不限）
     * @param feedbackType     反馈类型（空=不限）
     * @param slowThresholdMs  慢查询阈值（空=不筛慢查询）
     * @param limit            取数上限（调用方传 上限+1）
     * @return 行列表
     */
    @Select("""
            <script>
            SELECT h.id, h.user_id AS userId, h.kb_ids AS kbIdsJson, h.query_text AS queryText,
                   h.top_k AS topK, h.min_score AS minScore, h.search_mode AS searchMode,
                   h.elapsed_ms AS elapsedMs, h.status, h.chunk_count AS chunkCount,
                   h.chunk_summary AS chunkSummary, h.create_time AS createTime,
                   f.feedback_type AS feedbackType, f.feedback_comment AS feedbackComment
              FROM kb_rag_query_history h
              LEFT JOIN kb_rag_query_feedback f
                     ON f.query_history_id = h.id AND f.user_id = h.user_id
             WHERE h.create_time &gt;= #{startTime}
               AND h.create_time &lt;= #{endTime}
               AND h.kb_ids IS NOT NULL
               AND JSON_VALID(h.kb_ids)
               AND JSON_TYPE(h.kb_ids) = 'ARRAY'
               <if test="userId != null">AND h.user_id = #{userId}</if>
               <if test="kbIdsJson != null">AND JSON_OVERLAPS(h.kb_ids, CAST(#{kbIdsJson} AS JSON))</if>
               <if test="scopeKbIdsJson != null">AND JSON_OVERLAPS(h.kb_ids, CAST(#{scopeKbIdsJson} AS JSON))</if>
               <if test="feedbackType != null">AND f.feedback_type = #{feedbackType}</if>
               <if test="slowThresholdMs != null">AND h.elapsed_ms &gt; #{slowThresholdMs}</if>
             ORDER BY h.create_time DESC, h.id DESC
             LIMIT #{limit}
            </script>
            """)
    List<RagQueryExportItemVO> selectExportRows(@Param("startTime") LocalDateTime startTime,
                                                @Param("endTime") LocalDateTime endTime,
                                                @Param("userId") Long userId,
                                                @Param("kbIdsJson") String kbIdsJson,
                                                @Param("scopeKbIdsJson") String scopeKbIdsJson,
                                                @Param("feedbackType") String feedbackType,
                                                @Param("slowThresholdMs") Long slowThresholdMs,
                                                @Param("limit") long limit);

    /**
     * 批量取知识库名称（导出 CSV 展示"知识库名称"列；只返回未删除的库）。
     *
     * @param kbIds 知识库ID列表（非空）
     * @return 键 {@code kbId} / {@code kbName} 的 Map 列表
     */
    @Select("""
            <script>
            SELECT k.id AS kbId, k.name AS kbName
              FROM kb_knowledge_base k
             WHERE k.deleted = 0
               AND k.id IN
               <foreach collection="kbIds" item="item" open="(" separator="," close=")">#{item}</foreach>
            </script>
            """)
    List<java.util.Map<String, Object>> selectKbNames(@Param("kbIds") List<Long> kbIds);
}
