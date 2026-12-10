package com.enterprise.kb.rag.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.enterprise.kb.rag.entity.KbRagQueryHistory;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 【P3-08】RAG 检索历史 Mapper。
 *
 * <p><b>为什么用显式 SQL 而不是条件构造器</b>：</p>
 * <ul>
 *     <li>数据权限（只能看/删自己的）必须<b>下推到 SQL</b>，条件构造器容易在后续改动中被漏掉；</li>
 *     <li>按知识库筛选要命中 JSON 数组（{@code JSON_CONTAINS}），条件构造器表达不了；</li>
 *     <li>显式 SQL 让服务层可以脱离 Spring 做纯 Mockito 单测。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Mapper
@Repository
public interface KbRagQueryHistoryMapper extends BaseMapper<KbRagQueryHistory> {

    /**
     * 分页查询检索历史（创建时间倒序）。
     *
     * @param userId    用户ID（{@code null} 表示不按用户过滤，仅供管理员"查看全部"使用）
     * @param kbIdJson  知识库ID（JSON 字面量字符串，如 {@code "3"}；{@code null} 表示不筛选）
     * @param startTime 创建时间起（可空）
     * @param endTime   创建时间止（可空）
     * @param offset    偏移量
     * @param limit     条数
     * @return 历史记录（创建时间倒序）
     */
    @Select("""
            <script>
            SELECT * FROM kb_rag_query_history
            <where>
                <if test="userId != null">AND user_id = #{userId}</if>
                <if test="kbIdJson != null">
                    AND kb_ids IS NOT NULL AND JSON_VALID(kb_ids)
                    AND JSON_CONTAINS(kb_ids, #{kbIdJson})
                </if>
                <if test="startTime != null">AND create_time &gt;= #{startTime}</if>
                <if test="endTime != null">AND create_time &lt;= #{endTime}</if>
            </where>
            ORDER BY create_time DESC, id DESC
            LIMIT #{offset}, #{limit}
            </script>
            """)
    List<KbRagQueryHistory> pageHistory(@Param("userId") Long userId,
                                        @Param("kbIdJson") String kbIdJson,
                                        @Param("startTime") LocalDateTime startTime,
                                        @Param("endTime") LocalDateTime endTime,
                                        @Param("offset") long offset,
                                        @Param("limit") long limit);

    /**
     * 统计条数（筛选条件与 {@link #pageHistory} 完全一致，保证总数与列表一致）。
     *
     * @param userId    用户ID（{@code null} 表示不按用户过滤）
     * @param kbIdJson  知识库ID（JSON 字面量字符串，可空）
     * @param startTime 创建时间起（可空）
     * @param endTime   创建时间止（可空）
     * @return 条数
     */
    @Select("""
            <script>
            SELECT COUNT(1) FROM kb_rag_query_history
            <where>
                <if test="userId != null">AND user_id = #{userId}</if>
                <if test="kbIdJson != null">
                    AND kb_ids IS NOT NULL AND JSON_VALID(kb_ids)
                    AND JSON_CONTAINS(kb_ids, #{kbIdJson})
                </if>
                <if test="startTime != null">AND create_time &gt;= #{startTime}</if>
                <if test="endTime != null">AND create_time &lt;= #{endTime}</if>
            </where>
            </script>
            """)
    long countHistory(@Param("userId") Long userId,
                      @Param("kbIdJson") String kbIdJson,
                      @Param("startTime") LocalDateTime startTime,
                      @Param("endTime") LocalDateTime endTime);

    /**
     * 删除单条（<b>带 user_id 条件</b>：即使传入他人记录ID也不会删除，数据权限兜底在 SQL 层）。
     *
     * @param id     记录ID
     * @param userId 当前用户ID
     * @return 影响行数（0=不存在或不属于当前用户）
     */
    @Delete("DELETE FROM kb_rag_query_history WHERE id = #{id} AND user_id = #{userId}")
    int deleteByIdAndUser(@Param("id") Long id, @Param("userId") Long userId);

    /**
     * 批量删除（同样带 user_id 条件，只能删除自己的记录）。
     *
     * @param ids    记录ID列表（非空）
     * @param userId 当前用户ID
     * @return 实际删除行数
     */
    @Delete("""
            <script>
            DELETE FROM kb_rag_query_history
             WHERE user_id = #{userId}
               AND id IN
               <foreach collection="ids" item="item" open="(" separator="," close=")">#{item}</foreach>
            </script>
            """)
    int deleteOwnedBatch(@Param("ids") List<Long> ids, @Param("userId") Long userId);

    /**
     * 清理指定时间之前的历史（保留期治理用；{@code limit} 分批删除，调用方循环到返回 0）。
     *
     * @param before 时间上界
     * @param limit  单批最多删除条数
     * @return 实际删除条数
     */
    @Delete("""
            <script>
            DELETE FROM kb_rag_query_history
             WHERE create_time &lt; #{before}
             ORDER BY create_time ASC
             LIMIT #{limit}
            </script>
            """)
    int deleteExpired(@Param("before") LocalDateTime before, @Param("limit") int limit);

    /**
     * 【P4-03】按会话查检索历史（会话卡片展开时回填，创建时间正序便于按提问顺序展示）。
     *
     * <p>数据权限同样下推 SQL：{@code userId} 非空时只看自己；
     * 管理员查看他人会话时传 {@code null}（属于"看"的能力，与 P3-08 口径一致）。</p>
     *
     * @param sessionId 会话ID
     * @param userId    用户ID（{@code null} 表示不按用户过滤，仅管理员使用）
     * @param limit     最多返回条数
     * @return 历史记录（创建时间正序）
     */
    @Select("<script>SELECT * FROM kb_rag_query_history WHERE session_id = #{sessionId}"
            + "<if test='userId != null'> AND user_id = #{userId}</if>"
            + " ORDER BY create_time ASC, id ASC LIMIT #{limit}</script>")
    List<KbRagQueryHistory> listBySession(@Param("sessionId") String sessionId,
                                          @Param("userId") Long userId,
                                          @Param("limit") int limit);

    /**
     * 【P4-03】分页查询检索历史（附加会话过滤）。
     *
     * <p>与 {@link #pageHistory} 的差别只有一条 {@code session_id} 条件；
     * 独立方法而不是给原方法加参数，是为了不改动存量调用方（P3-08 的单测与职责边界）。</p>
     *
     * @param userId    用户ID（{@code null} 表示不按用户过滤）
     * @param kbIdJson  知识库ID（JSON 字面量，可空）
     * @param sessionId 会话ID（非空）
     * @param startTime 创建时间起（可空）
     * @param endTime   创建时间止（可空）
     * @param offset    偏移量
     * @param limit     条数
     * @return 历史记录（创建时间倒序）
     */
    @Select("""
            <script>
            SELECT * FROM kb_rag_query_history
            <where>
                <if test="userId != null">AND user_id = #{userId}</if>
                <if test="kbIdJson != null">
                    AND kb_ids IS NOT NULL AND JSON_VALID(kb_ids)
                    AND JSON_CONTAINS(kb_ids, #{kbIdJson})
                </if>
                AND session_id = #{sessionId}
                <if test="startTime != null">AND create_time &gt;= #{startTime}</if>
                <if test="endTime != null">AND create_time &lt;= #{endTime}</if>
            </where>
            ORDER BY create_time DESC, id DESC
            LIMIT #{offset}, #{limit}
            </script>
            """)
    List<KbRagQueryHistory> pageHistoryBySession(@Param("userId") Long userId,
                                                 @Param("kbIdJson") String kbIdJson,
                                                 @Param("sessionId") String sessionId,
                                                 @Param("startTime") LocalDateTime startTime,
                                                 @Param("endTime") LocalDateTime endTime,
                                                 @Param("offset") long offset,
                                                 @Param("limit") long limit);

    /**
     * 【P4-03】统计条数（筛选条件与 {@link #pageHistoryBySession} 完全一致）。
     *
     * @param userId    用户ID（{@code null} 表示不按用户过滤）
     * @param kbIdJson  知识库ID（JSON 字面量，可空）
     * @param sessionId 会话ID（非空）
     * @param startTime 创建时间起（可空）
     * @param endTime   创建时间止（可空）
     * @return 条数
     */
    @Select("""
            <script>
            SELECT COUNT(1) FROM kb_rag_query_history
            <where>
                <if test="userId != null">AND user_id = #{userId}</if>
                <if test="kbIdJson != null">
                    AND kb_ids IS NOT NULL AND JSON_VALID(kb_ids)
                    AND JSON_CONTAINS(kb_ids, #{kbIdJson})
                </if>
                AND session_id = #{sessionId}
                <if test="startTime != null">AND create_time &gt;= #{startTime}</if>
                <if test="endTime != null">AND create_time &lt;= #{endTime}</if>
            </where>
            </script>
            """)
    long countHistoryBySession(@Param("userId") Long userId,
                               @Param("kbIdJson") String kbIdJson,
                               @Param("sessionId") String sessionId,
                               @Param("startTime") LocalDateTime startTime,
                               @Param("endTime") LocalDateTime endTime);
}
