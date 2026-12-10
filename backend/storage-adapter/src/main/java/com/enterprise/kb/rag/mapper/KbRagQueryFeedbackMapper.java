package com.enterprise.kb.rag.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.enterprise.kb.rag.dto.RagQueryFeedbackResponse;
import com.enterprise.kb.rag.entity.KbRagQueryFeedback;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 【P3-09】检索结果反馈 Mapper。
 *
 * <p>与 P3-08 的 Mapper 同一口径：关键条件（用户归属、唯一性）用<b>显式 SQL</b>，
 * 便于审计与单测；管理端列表需要联表取检索 query，用显式 JOIN 一次查完，
 * 避免"列表 N 条再回查 N 次历史"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Mapper
@Repository
public interface KbRagQueryFeedbackMapper extends BaseMapper<KbRagQueryFeedback> {

    /**
     * 查询某用户对某条检索历史的反馈（唯一索引保证最多一条）。
     *
     * @param userId         用户ID
     * @param queryHistoryId 检索历史ID
     * @return 反馈；不存在返回 null
     */
    @Select("SELECT * FROM kb_rag_query_feedback "
            + "WHERE user_id = #{userId} AND query_history_id = #{queryHistoryId}")
    KbRagQueryFeedback selectByUserAndHistory(@Param("userId") Long userId,
                                             @Param("queryHistoryId") Long queryHistoryId);

    /**
     * 更新反馈（切换点赞/点踩或补充评语）。
     *
     * @param id              反馈ID
     * @param feedbackType    反馈类型
     * @param feedbackComment 评语（可空）
     * @param updateTime      更新时间
     * @return 影响行数
     */
    @Update("""
            UPDATE kb_rag_query_feedback
               SET feedback_type = #{feedbackType},
                   feedback_comment = #{feedbackComment},
                   update_time = #{updateTime}
             WHERE id = #{id}
               AND user_id = #{userId}
            """)
    int updateFeedback(@Param("id") Long id,
                       @Param("userId") Long userId,
                       @Param("feedbackType") String feedbackType,
                       @Param("feedbackComment") String feedbackComment,
                       @Param("updateTime") LocalDateTime updateTime);

    /**
     * 查询某用户对某条检索历史的反馈内容（含关联检索 query，供详情弹窗回显）。
     *
     * @param userId         用户ID
     * @param queryHistoryId 检索历史ID
     * @return 反馈响应；不存在返回 null
     */
    @Select("""
            SELECT f.id, f.query_history_id, f.user_id, f.feedback_type, f.feedback_comment,
                   f.create_time, f.update_time, h.query_text AS query_text
              FROM kb_rag_query_feedback f
              LEFT JOIN kb_rag_query_history h ON h.id = f.query_history_id
             WHERE f.user_id = #{userId} AND f.query_history_id = #{queryHistoryId}
            """)
    RagQueryFeedbackResponse selectResponseByUserAndHistory(@Param("userId") Long userId,
                                                            @Param("queryHistoryId") Long queryHistoryId);

    /**
     * 管理端分页查询全量反馈（联表带出检索 query）。
     *
     * @param startTime    提交时间起（可空）
     * @param endTime      提交时间止（可空）
     * @param feedbackType 反馈类型（可空）
     * @param offset       偏移量
     * @param limit        条数
     * @return 反馈列表（最近更新在前）
     */
    @Select("""
            <script>
            SELECT f.id, f.query_history_id, f.user_id, f.feedback_type, f.feedback_comment,
                   f.create_time, f.update_time, h.query_text AS query_text
              FROM kb_rag_query_feedback f
              LEFT JOIN kb_rag_query_history h ON h.id = f.query_history_id
            <where>
                <if test="startTime != null">AND f.create_time &gt;= #{startTime}</if>
                <if test="endTime != null">AND f.create_time &lt;= #{endTime}</if>
                <if test="feedbackType != null and feedbackType != ''">AND f.feedback_type = #{feedbackType}</if>
            </where>
             ORDER BY f.update_time DESC, f.id DESC
             LIMIT #{offset}, #{limit}
            </script>
            """)
    List<RagQueryFeedbackResponse> pageFeedbacks(@Param("startTime") LocalDateTime startTime,
                                                 @Param("endTime") LocalDateTime endTime,
                                                 @Param("feedbackType") String feedbackType,
                                                 @Param("offset") long offset,
                                                 @Param("limit") long limit);

    /**
     * 统计全量反馈条数（条件与 {@link #pageFeedbacks} 完全一致）。
     *
     * @param startTime    提交时间起（可空）
     * @param endTime      提交时间止（可空）
     * @param feedbackType 反馈类型（可空）
     * @return 条数
     */
    @Select("""
            <script>
            SELECT COUNT(1) FROM kb_rag_query_feedback f
            <where>
                <if test="startTime != null">AND f.create_time &gt;= #{startTime}</if>
                <if test="endTime != null">AND f.create_time &lt;= #{endTime}</if>
                <if test="feedbackType != null and feedbackType != ''">AND f.feedback_type = #{feedbackType}</if>
            </where>
            </script>
            """)
    long countFeedbacks(@Param("startTime") LocalDateTime startTime,
                        @Param("endTime") LocalDateTime endTime,
                        @Param("feedbackType") String feedbackType);
}
