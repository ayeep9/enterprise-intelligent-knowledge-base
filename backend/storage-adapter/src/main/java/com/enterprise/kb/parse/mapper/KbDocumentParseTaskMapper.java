package com.enterprise.kb.parse.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.enterprise.kb.parse.entity.KbDocumentParseTask;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 【P2-16】文档解析任务 Mapper。
 *
 * <p><b>为什么需要手写 SQL（而不是全部用 {@code Wrappers}）</b>：
 * 调度器的正确性建立在两条"必须由数据库原子保证"的语句上——</p>
 * <ol>
 *     <li>{@link #claimTask}：<b>原子抢占</b>。多实例、多线程同时消费同一条任务时，
 *         {@code WHERE task_status = 0} 条件是唯一的裁决者，影响行数 = 1 的那一方才有权执行解析；</li>
 *     <li>{@link #leaseForDispatch}：<b>投递租约</b>。兜底扫描（DB → Redis）用它把
 *         {@code next_execute_time} 向后推迟一个租约窗，避免同一轮/相邻轮次把同一条任务
 *         反复塞进 Redis 造成队列膨胀；租约到期仍未被执行则自动再次投递，不会丢任务。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
public interface KbDocumentParseTaskMapper extends BaseMapper<KbDocumentParseTask> {

    /**
     * 原子抢占任务：仅当任务仍处于「排队(0)」时才置为「运行(1)」。
     *
     * <p>这是"多实例防重复消费"的第二道保障（第一道是 Redis 任务锁）：
     * 即使两个实例同时拿到同一条任务，也只有一个能把 0 改成 1，
     * 另一方影响行数为 0，直接放弃执行。</p>
     *
     * @param id  任务ID
     * @param now 当前时间（同时写入 started_at 与 update_time）
     * @return 影响行数；1 表示抢占成功
     */
    @Update("""
            UPDATE kb_document_parse_task
               SET task_status = 1,
                   started_at  = #{now},
                   update_time = #{now}
             WHERE id = #{id}
               AND task_status = 0
            """)
    int claimTask(@Param("id") Long id, @Param("now") LocalDateTime now);

    /**
     * 查询到期需要投递的任务（兜底对账入口）。
     *
     * <p>覆盖三类：排队(0) 但可能因 Redis 丢消息而一直没人消费的任务、
     * 可重试失败(3) 与 超时(4) 且退避时间已到的任务。</p>
     *
     * @param now   当前时间
     * @param limit 单轮上限，避免一次扫描把大批任务塞进队列
     * @return 到期任务列表
     */
    @Select("""
            SELECT * FROM kb_document_parse_task
             WHERE task_status IN (0, 3, 4)
               AND next_execute_time IS NOT NULL
               AND next_execute_time <= #{now}
             ORDER BY next_execute_time ASC, id ASC
             LIMIT #{limit}
            """)
    List<KbDocumentParseTask> selectDueTasks(@Param("now") LocalDateTime now, @Param("limit") int limit);

    /**
     * 抢占投递租约：把任务的下次投递时间推迟到 {@code leaseUntil}，抢占成功者负责投递到 Redis。
     *
     * <p>条件里同时带上 {@code task_status = fromStatus} 与 {@code next_execute_time <= now}，
     * 保证"同一个到期窗口内只有一次投递"：并发实例里只有一个能把时间推走。</p>
     *
     * @param id         任务ID
     * @param fromStatus 期望的当前状态（0/3/4）
     * @param now        当前时间
     * @param leaseUntil 租约到期时间（下一次允许投递的时间）
     * @return 影响行数；1 表示本次投递归我负责
     */
    @Update("""
            UPDATE kb_document_parse_task
               SET task_status       = 0,
                   next_execute_time = #{leaseUntil},
                   update_time       = #{now}
             WHERE id = #{id}
               AND task_status = #{fromStatus}
               AND next_execute_time IS NOT NULL
               AND next_execute_time <= #{now}
            """)
    int leaseForDispatch(@Param("id") Long id,
                         @Param("fromStatus") int fromStatus,
                         @Param("now") LocalDateTime now,
                         @Param("leaseUntil") LocalDateTime leaseUntil);

    /**
     * 把「运行中」的任务放回排队（执行前发现文档正在被别的入口解析时使用）。
     *
     * <p>刻意<b>不</b>递增重试计数：这种情况不是解析失败，而是任务让位，
     * 计次会让正常的排队等待被误判成失败。</p>
     *
     * @param id        任务ID
     * @param now       当前时间
     * @param nextTime  下次执行时间
     * @return 影响行数
     */
    @Update("""
            UPDATE kb_document_parse_task
               SET task_status       = 0,
                   next_execute_time = #{nextTime},
                   update_time       = #{now}
             WHERE id = #{id}
               AND task_status = 1
            """)
    int releaseToQueue(@Param("id") Long id,
                       @Param("now") LocalDateTime now,
                       @Param("nextTime") LocalDateTime nextTime);

    /**
     * 查询「运行中」但已超过执行超时阈值的任务（消费者所在进程崩溃/被强杀时留下的残局）。
     *
     * <p>正常超时由消费者线程的 {@code Future.get(timeout)} 捕获；
     * 这条查询兜的是"消费者进程整体消失、连超时都没人报"的情况。</p>
     *
     * @param deadline started_at 早于该时间的运行中任务视为僵尸
     * @param limit    单轮上限
     * @return 僵尸任务列表
     */
    @Select("""
            SELECT * FROM kb_document_parse_task
             WHERE task_status = 1
               AND (started_at IS NULL OR started_at <= #{deadline})
             ORDER BY started_at ASC
             LIMIT #{limit}
            """)
    List<KbDocumentParseTask> selectStuckRunningTasks(@Param("deadline") LocalDateTime deadline,
                                                      @Param("limit") int limit);
}
