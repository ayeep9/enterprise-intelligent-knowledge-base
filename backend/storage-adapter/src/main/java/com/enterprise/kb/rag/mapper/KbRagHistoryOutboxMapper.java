package com.enterprise.kb.rag.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.enterprise.kb.rag.entity.KbRagHistoryOutbox;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 【P4-03】检索历史 outbox Mapper。
 *
 * <p>只做三件事：取待重试批次、累加重试次数（顺延下次时间）、标记死信。
 * 复杂的调度逻辑留在服务层，SQL 保持可读、可被单测 mock。</p>
 *
 * @author 企业智能知识库项目组
 */
@Mapper
@Repository
public interface KbRagHistoryOutboxMapper extends BaseMapper<KbRagHistoryOutbox> {

    /** 状态：待重试 */
    String STATUS_PENDING = "PENDING";

    /** 状态：死信 */
    String STATUS_DEAD = "DEAD";

    /** 状态：【P4-04】已人工丢弃（终态，不再重试） */
    String STATUS_DISCARDED = "DISCARDED";

    /**
     * 取一批到期的待重试记录（按下次重试时间升序，先到先试）。
     *
     * @param now   当前时间
     * @param limit 单批上限
     * @return 待重试记录
     */
    @Select("""
            SELECT * FROM kb_rag_history_outbox
             WHERE status = 'PENDING' AND next_retry_at <= #{now}
             ORDER BY next_retry_at ASC, outbox_id ASC
             LIMIT #{limit}
            """)
    List<KbRagHistoryOutbox> selectDue(@Param("now") LocalDateTime now, @Param("limit") int limit);

    /**
     * 重试失败：累加次数并顺延下次重试时间。
     *
     * @param outboxId    记录ID
     * @param retryCount  新的重试次数
     * @param lastError   失败原因（已截断）
     * @param nextRetryAt 下次重试时间
     * @param updateTime  更新时间
     * @return 影响行数
     */
    @Update("""
            UPDATE kb_rag_history_outbox
               SET retry_count = #{retryCount},
                   last_error = #{lastError},
                   next_retry_at = #{nextRetryAt},
                   update_time = #{updateTime}
             WHERE outbox_id = #{outboxId} AND status = 'PENDING'
            """)
    int markRetried(@Param("outboxId") Long outboxId,
                    @Param("retryCount") int retryCount,
                    @Param("lastError") String lastError,
                    @Param("nextRetryAt") LocalDateTime nextRetryAt,
                    @Param("updateTime") LocalDateTime updateTime);

    /**
     * 标记死信（不再自动重试，留表供运维排查）。
     *
     * @param outboxId   记录ID
     * @param lastError  最终失败原因
     * @param updateTime 更新时间
     * @return 影响行数
     */
    @Update("""
            UPDATE kb_rag_history_outbox
               SET status = 'DEAD', last_error = #{lastError}, update_time = #{updateTime}
             WHERE outbox_id = #{outboxId}
            """)
    int markDead(@Param("outboxId") Long outboxId,
                 @Param("lastError") String lastError,
                 @Param("updateTime") LocalDateTime updateTime);

    /**
     * 统计某状态的数量（死信堆积监控用）。
     *
     * @param status 状态
     * @return 数量
     */
    @Select("SELECT COUNT(1) FROM kb_rag_history_outbox WHERE status = #{status}")
    long countByStatus(@Param("status") String status);

    /**
     * 【P4-04】人工重放：DEAD → PENDING，重试次数清零、错误清空、立即可被扫描。
     *
     * <p>{@code WHERE status = 'DEAD'} 是并发与误操作的第二道闸：即使两个运维同时点重放，
     * 也只有第一个能改成功（返回 1），第二个返回 0 由服务层提示"状态已变化"。</p>
     *
     * @param outboxId    记录ID
     * @param nextRetryAt 下次重试时间（一般为当前时间，让扫描器立刻拾取）
     * @param updateTime  更新时间
     * @return 影响行数（1=成功，0=状态不匹配或记录不存在）
     */
    @Update("""
            UPDATE kb_rag_history_outbox
               SET status = 'PENDING',
                   retry_count = 0,
                   last_error = NULL,
                   next_retry_at = #{nextRetryAt},
                   update_time = #{updateTime}
             WHERE outbox_id = #{outboxId} AND status = 'DEAD'
            """)
    int markReplay(@Param("outboxId") Long outboxId,
                   @Param("nextRetryAt") LocalDateTime nextRetryAt,
                   @Param("updateTime") LocalDateTime updateTime);

    /**
     * 【P4-04】人工丢弃：DEAD → DISCARDED（终态，保留行用于审计）。
     *
     * @param outboxId   记录ID
     * @param reason     丢弃原因（写入 last_error，覆盖原始失败原因前请先确认已排查）
     * @param updateTime 更新时间
     * @return 影响行数（1=成功，0=状态不匹配或记录不存在）
     */
    @Update("""
            UPDATE kb_rag_history_outbox
               SET status = 'DISCARDED',
                   last_error = #{reason},
                   update_time = #{updateTime}
             WHERE outbox_id = #{outboxId} AND status = 'DEAD'
            """)
    int markDiscarded(@Param("outboxId") Long outboxId,
                      @Param("reason") String reason,
                      @Param("updateTime") LocalDateTime updateTime);

    /**
     * 【P4-04】按状态取一批记录（批量重放用，只取 DEAD）。
     *
     * @param limit 单批上限
     * @return 死信记录（按主键升序，先入先处理）
     */
    @Select("""
            SELECT * FROM kb_rag_history_outbox
             WHERE status = 'DEAD'
             ORDER BY outbox_id ASC
             LIMIT #{limit}
            """)
    List<KbRagHistoryOutbox> selectDead(@Param("limit") int limit);

    /**
     * 【P4-05】取一批"已过 TTL 的死信"（自动过期丢弃用）。
     *
     * <p>条件只有 {@code status='DEAD' AND create_time < cutoff}：未到 TTL 的死信不会被碰，
     * 也让"人工重放优先"的语义成立——只要在 TTL 内被重放，状态就不再是 DEAD。</p>
     *
     * @param cutoff 过期截止时间（now - TTL 天）
     * @param limit  单批上限
     * @return 过期死信（按创建时间升序，先老后新）
     */
    @Select("""
            SELECT * FROM kb_rag_history_outbox
             WHERE status = 'DEAD'
               AND create_time < #{cutoff}
             ORDER BY create_time ASC, outbox_id ASC
             LIMIT #{limit}
            """)
    List<KbRagHistoryOutbox> selectExpiredDead(@Param("cutoff") LocalDateTime cutoff,
                                               @Param("limit") int limit);
}
