package com.enterprise.kb.rag.mapper;

import com.enterprise.kb.rag.dto.RagFailureCaseExportRowVO;
import com.enterprise.kb.rag.dto.RagFailureCaseVO;
import com.enterprise.kb.rag.label.RagLabelFilter;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 【P3-11】失败案例挖掘 Mapper（<b>只读</b>）。
 *
 * <p><b>案例定义</b>：{@code h.status IN ('fail','partial_fail')} <b>或</b> {@code f.feedback_type = 'dislike'}
 * —— 即"检索失败"与"用户点踩"两类 BadCase 的并集；在此基础上再叠加状态/反馈类型/知识库/关键词筛选。</p>
 *
 * <p><b>为什么 JOIN 上带 {@code f.user_id = h.user_id}</b>：反馈的唯一键是
 * {@code (user_id, query_history_id)}，而反馈只能提交到自己的检索历史（P3-09 的归属校验），
 * 因此"反馈属于该历史的所有者"这一条 JOIN 条件把关联<b>钳成了 1:1</b>：
 * 一条历史最多带出一条反馈，既避免结果行重复（COUNT 与列表口径一致），
 * 也让"点踩筛选"有确定语义。</p>
 *
 * <p><b>性能与安全约定（每条 SQL 都遵守）</b>：</p>
 * <ul>
 *     <li><b>时间范围必填</b>：{@code startTime/endTime} 是方法必填参数且不做 {@code <if>} 包裹，
 *         从签名上杜绝"无时间条件全表扫描"（服务层保证最多 90 天）；</li>
 *     <li><b>不使用 {@code SELECT *}</b>：只取展示/导出需要的列，不读文档正文相关大字段；</li>
 *     <li><b>知识库范围下推</b>：调用者能看的范围（{@code scopeKbIdsJson}）与用户勾选（{@code kbIdsJson}）
 *         都作为 SQL 条件，不做"查回来再过滤"；</li>
 *     <li><b>导出限量</b>：导出查询由调用方传入 {@code EXPORT_MAX + 1}，用"多取一条"判断是否超限，
 *         不需要额外再查一次总数。</li>
 * </ul>
 *
 * <p><b>【P3-12】标签筛选片段在三处 SQL 里各出现一次</b>（{@link #selectCases}、{@link #countCases}、
 * {@link #selectExportRows}）：本项目 Mapper 全部是注解方式，MyBatis 的 {@code <include>} 只能引用
 * XML 里的 {@code <sql>} 片段，注解里不可用，因此只能重复。改标签条件时必须<b>三处同时改</b>，
 * 否则会出现"列表过滤了但总数没过滤"的分页错乱。</p>
 *
 * @author 企业智能知识库项目组
 */
@Mapper
@Repository
public interface RagFailureCaseMapper {

    /**
     * 分页查询失败案例（多条件筛选）。
     *
     * @param startTime      检索时间起（含）
     * @param endTime        检索时间止（含）
     * @param status         检索状态（{@code fail}/{@code partial_fail}；空=不限）
     * @param feedbackType   反馈类型（{@code like}/{@code dislike}；空=不限）
     * @param keywordPattern query 关键词 LIKE 模式（已转义，含 {@code %}；空=不限）
     * @param kbIdsJson      用户勾选的知识库范围 JSON（{@code null}=不限）
     * @param scopeKbIdsJson 调用者可读的知识库范围 JSON（{@code null}=全量，管理员）
     * @param labelFilter    【P3-12】标签筛选（{@code null}/空=不限；多标签为"任一命中"）
     * @param offset         偏移量
     * @param limit          条数
     * @return 案例列表（检索时间倒序）
     */
    @Select("""
            <script>
            SELECT h.id                AS id,
                   h.query_text        AS queryText,
                   h.kb_ids            AS kbIdsJson,
                   h.status            AS status,
                   h.chunk_count       AS chunkCount,
                   h.chunk_summary     AS chunkSummary,
                   h.extra_json        AS extraJson,
                   h.create_time       AS createTime,
                   f.feedback_type     AS feedbackType,
                   f.feedback_comment  AS feedbackComment
              FROM kb_rag_query_history h
              LEFT JOIN kb_rag_query_feedback f
                     ON f.query_history_id = h.id AND f.user_id = h.user_id
             WHERE h.create_time &gt;= #{startTime}
               AND h.create_time &lt;= #{endTime}
               AND h.kb_ids IS NOT NULL
               AND JSON_VALID(h.kb_ids)
               AND JSON_TYPE(h.kb_ids) = 'ARRAY'
               AND (h.status IN ('fail', 'partial_fail') OR f.feedback_type = 'dislike')
            <if test="status != null and status != ''">AND h.status = #{status}</if>
            <if test="feedbackType != null and feedbackType != ''">AND f.feedback_type = #{feedbackType}</if>
            <if test="keywordPattern != null and keywordPattern != ''">AND h.query_text LIKE #{keywordPattern}</if>
            <if test="kbIdsJson != null">AND JSON_OVERLAPS(h.kb_ids, CAST(#{kbIdsJson} AS JSON))</if>
            <if test="scopeKbIdsJson != null">AND JSON_OVERLAPS(h.kb_ids, CAST(#{scopeKbIdsJson} AS JSON))</if>
            <if test="labelFilter != null and !labelFilter.isEmpty()">
            AND (
            <if test="labelFilter.labelsJson != null">(JSON_TYPE(h.extra_json->'$.case_labels') = 'ARRAY' AND JSON_OVERLAPS(h.extra_json->'$.case_labels', CAST(#{labelFilter.labelsJson} AS JSON)))</if>
            <if test="labelFilter.labelsJson != null and labelFilter.includeDislike">OR</if>
            <if test="labelFilter.includeDislike">f.feedback_type = 'dislike'</if>
            )
            </if>
             ORDER BY h.create_time DESC, h.id DESC
             LIMIT #{offset}, #{limit}
            </script>
            """)
    List<RagFailureCaseVO> selectCases(@Param("startTime") LocalDateTime startTime,
                                       @Param("endTime") LocalDateTime endTime,
                                       @Param("status") String status,
                                       @Param("feedbackType") String feedbackType,
                                       @Param("keywordPattern") String keywordPattern,
                                       @Param("kbIdsJson") String kbIdsJson,
                                       @Param("scopeKbIdsJson") String scopeKbIdsJson,
                                       @Param("labelFilter") RagLabelFilter labelFilter,
                                       @Param("offset") long offset,
                                       @Param("limit") long limit);

    /**
     * 统计失败案例条数（筛选条件与 {@link #selectCases} 完全一致，保证总数与列表一致）。
     *
     * <p>JOIN 已钳为 1:1，因此 {@code COUNT(1)} 与列表行数一致（无需 DISTINCT）。</p>
     *
     * @param startTime      检索时间起（含）
     * @param endTime        检索时间止（含）
     * @param status         检索状态（可空）
     * @param feedbackType   反馈类型（可空）
     * @param keywordPattern 关键词模式（可空）
     * @param kbIdsJson      用户勾选知识库范围（可空）
     * @param scopeKbIdsJson 调用者可读知识库范围（可空=全量）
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
               AND (h.status IN ('fail', 'partial_fail') OR f.feedback_type = 'dislike')
            <if test="status != null and status != ''">AND h.status = #{status}</if>
            <if test="feedbackType != null and feedbackType != ''">AND f.feedback_type = #{feedbackType}</if>
            <if test="keywordPattern != null and keywordPattern != ''">AND h.query_text LIKE #{keywordPattern}</if>
            <if test="kbIdsJson != null">AND JSON_OVERLAPS(h.kb_ids, CAST(#{kbIdsJson} AS JSON))</if>
            <if test="scopeKbIdsJson != null">AND JSON_OVERLAPS(h.kb_ids, CAST(#{scopeKbIdsJson} AS JSON))</if>
            <if test="labelFilter != null and !labelFilter.isEmpty()">
            AND (
            <if test="labelFilter.labelsJson != null">(JSON_TYPE(h.extra_json->'$.case_labels') = 'ARRAY' AND JSON_OVERLAPS(h.extra_json->'$.case_labels', CAST(#{labelFilter.labelsJson} AS JSON)))</if>
            <if test="labelFilter.labelsJson != null and labelFilter.includeDislike">OR</if>
            <if test="labelFilter.includeDislike">f.feedback_type = 'dislike'</if>
            )
            </if>
            </script>
            """)
    long countCases(@Param("startTime") LocalDateTime startTime,
                    @Param("endTime") LocalDateTime endTime,
                    @Param("status") String status,
                    @Param("feedbackType") String feedbackType,
                    @Param("keywordPattern") String keywordPattern,
                    @Param("kbIdsJson") String kbIdsJson,
                    @Param("scopeKbIdsJson") String scopeKbIdsJson,
                    @Param("labelFilter") RagLabelFilter labelFilter);

    /**
     * 导出查询：与分页同一套条件，但只取导出列，并<b>多取一条</b>用于判断是否超过导出上限。
     *
     * @param startTime      检索时间起（含）
     * @param endTime        检索时间止（含）
     * @param status         检索状态（可空）
     * @param feedbackType   反馈类型（可空）
     * @param keywordPattern 关键词模式（可空）
     * @param kbIdsJson      勾选知识库范围（可空）
     * @param scopeKbIdsJson 可读知识库范围（可空=全量）
     * @param limit          取数上限（调用方传 {@code 上限 + 1}）
     * @return 导出行（检索时间倒序）
     */
    @Select("""
            <script>
            SELECT h.query_text       AS queryText,
                   h.kb_ids           AS kbIdsJson,
                   h.status           AS status,
                   h.chunk_summary    AS chunkSummary,
                   h.extra_json       AS extraJson,
                   h.create_time      AS createTime,
                   f.feedback_type    AS feedbackType,
                   f.feedback_comment AS feedbackComment
              FROM kb_rag_query_history h
              LEFT JOIN kb_rag_query_feedback f
                     ON f.query_history_id = h.id AND f.user_id = h.user_id
             WHERE h.create_time &gt;= #{startTime}
               AND h.create_time &lt;= #{endTime}
               AND h.kb_ids IS NOT NULL
               AND JSON_VALID(h.kb_ids)
               AND JSON_TYPE(h.kb_ids) = 'ARRAY'
               AND (h.status IN ('fail', 'partial_fail') OR f.feedback_type = 'dislike')
            <if test="status != null and status != ''">AND h.status = #{status}</if>
            <if test="feedbackType != null and feedbackType != ''">AND f.feedback_type = #{feedbackType}</if>
            <if test="keywordPattern != null and keywordPattern != ''">AND h.query_text LIKE #{keywordPattern}</if>
            <if test="kbIdsJson != null">AND JSON_OVERLAPS(h.kb_ids, CAST(#{kbIdsJson} AS JSON))</if>
            <if test="scopeKbIdsJson != null">AND JSON_OVERLAPS(h.kb_ids, CAST(#{scopeKbIdsJson} AS JSON))</if>
            <if test="labelFilter != null and !labelFilter.isEmpty()">
            AND (
            <if test="labelFilter.labelsJson != null">(JSON_TYPE(h.extra_json->'$.case_labels') = 'ARRAY' AND JSON_OVERLAPS(h.extra_json->'$.case_labels', CAST(#{labelFilter.labelsJson} AS JSON)))</if>
            <if test="labelFilter.labelsJson != null and labelFilter.includeDislike">OR</if>
            <if test="labelFilter.includeDislike">f.feedback_type = 'dislike'</if>
            )
            </if>
             ORDER BY h.create_time DESC, h.id DESC
             LIMIT #{limit}
            </script>
            """)
    List<RagFailureCaseExportRowVO> selectExportRows(@Param("startTime") LocalDateTime startTime,
                                                     @Param("endTime") LocalDateTime endTime,
                                                     @Param("status") String status,
                                                     @Param("feedbackType") String feedbackType,
                                                     @Param("keywordPattern") String keywordPattern,
                                                     @Param("kbIdsJson") String kbIdsJson,
                                                     @Param("scopeKbIdsJson") String scopeKbIdsJson,
                                                     @Param("labelFilter") RagLabelFilter labelFilter,
                                                     @Param("limit") long limit);

    /**
     * 批量查询知识库名称（供案例行的 {@code kbIds} 映射成可读名称，一次查完不做 N 次回查）。
     *
     * @param kbIds 知识库ID列表（非空）
     * @return 每行含 {@code kbId}、{@code kbName} 两个键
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
    List<Map<String, Object>> selectKbNames(@Param("kbIds") List<Long> kbIds);
}
