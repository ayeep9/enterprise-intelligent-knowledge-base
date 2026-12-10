package com.enterprise.kb.async.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.enterprise.kb.async.entity.KbAsyncMessage;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 【P2-27】站内消息 Mapper。
 *
 * <p>与任务中心一致：列表/更新一律用显式 SQL（可审计、也便于脱离 Spring 单测），
 * 状态更新带"只改未读"这类守卫，保证重复标记已读天然幂等。</p>
 *
 * @author 企业智能知识库项目组
 */
@Mapper
@Repository
public interface KbAsyncMessageMapper extends BaseMapper<KbAsyncMessage> {

    /**
     * 分页查询某用户的消息（<b>未读优先</b>，其次按创建时间倒序）。
     *
     * @param receiverId 接收人
     * @param readFlag   已读过滤（可空：不过滤）
     * @param offset     偏移量
     * @param limit      条数
     * @return 消息列表
     */
    @Select("""
            <script>
            SELECT * FROM kb_async_message
             WHERE receiver_id = #{receiverId}
            <if test="readFlag != null">AND read_flag = #{readFlag}</if>
             ORDER BY read_flag ASC, create_time DESC, msg_id DESC
             LIMIT #{offset}, #{limit}
            </script>
            """)
    List<KbAsyncMessage> pageMessages(@Param("receiverId") Long receiverId,
                                      @Param("readFlag") Integer readFlag,
                                      @Param("offset") long offset,
                                      @Param("limit") long limit);

    /**
     * 统计某用户消息数（与分页条件一致）。
     *
     * @param receiverId 接收人
     * @param readFlag   已读过滤（可空）
     * @return 条数
     */
    @Select("""
            <script>
            SELECT COUNT(1) FROM kb_async_message
             WHERE receiver_id = #{receiverId}
            <if test="readFlag != null">AND read_flag = #{readFlag}</if>
            </script>
            """)
    long countMessages(@Param("receiverId") Long receiverId, @Param("readFlag") Integer readFlag);

    /**
     * 未读消息数（页面角标用）。
     *
     * @param receiverId 接收人
     * @return 未读条数
     */
    @Select("SELECT COUNT(1) FROM kb_async_message WHERE receiver_id = #{receiverId} AND read_flag = 0")
    long countUnread(@Param("receiverId") Long receiverId);

    /**
     * 标记单条已读（仅限本人消息；已读时影响行数为 0，天然幂等）。
     *
     * @param msgId      消息ID
     * @param receiverId 接收人
     * @return 影响行数
     */
    @Update("UPDATE kb_async_message SET read_flag = 1 "
            + "WHERE msg_id = #{msgId} AND receiver_id = #{receiverId} AND read_flag = 0")
    int markRead(@Param("msgId") Long msgId, @Param("receiverId") Long receiverId);

    /**
     * 批量标记某用户全部未读消息为已读。
     *
     * @param receiverId 接收人
     * @return 影响行数
     */
    @Update("UPDATE kb_async_message SET read_flag = 1 WHERE receiver_id = #{receiverId} AND read_flag = 0")
    int markAllRead(@Param("receiverId") Long receiverId);

    /**
     * 判断某任务是否已存在指定标题前缀的告警消息（卡住告警去重）。
     *
     * @param taskId 任务ID
     * @param prefix 标题前缀
     * @return 已存在条数
     */
    @Select("SELECT COUNT(1) FROM kb_async_message WHERE task_id = #{taskId} AND title LIKE CONCAT(#{prefix}, '%')")
    long countByTaskAndTitlePrefix(@Param("taskId") String taskId, @Param("prefix") String prefix);

    /**
     * 删除过期消息（分批：调用方循环调用直到返回 0）。
     *
     * @param before 时间上界（创建时间早于它视为过期）
     * @param limit  单批最多删除条数
     * @return 实际删除条数
     */
    @Delete("""
            <script>
            DELETE FROM kb_async_message
             WHERE create_time &lt; #{before}
             ORDER BY create_time ASC
             LIMIT #{limit}
            </script>
            """)
    int deleteExpired(@Param("before") LocalDateTime before, @Param("limit") int limit);
}
