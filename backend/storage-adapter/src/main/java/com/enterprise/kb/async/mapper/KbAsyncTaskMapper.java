package com.enterprise.kb.async.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.enterprise.kb.async.entity.KbAsyncTask;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 【P2-26】异步任务 Mapper。
 *
 * <p>说明：状态/进度更新一律用<b>显式 SQL</b>而不是 MyBatis-Plus 的条件构造器，原因有二：
 * ① 更新条件里带状态守卫（终态不可回退、取消只作用于未结束任务），显式 SQL 更直观且可审计；
 * ② 纯 Mockito 单测不会初始化 MP 的实体缓存，显式 SQL 让服务层可以脱离 Spring 单独测试。</p>
 *
 * @author 企业智能知识库项目组
 */
@Mapper
@Repository
public interface KbAsyncTaskMapper extends BaseMapper<KbAsyncTask> {

    /**
     * 更新运行态进度（只更新未结束的任务：终态任务不再被进度覆盖）。
     *
     * @param taskId          任务ID
     * @param processedCount  已完成条目数
     * @param failedCount     失败条目数
     * @param progressPercent 进度百分比
     * @return 影响行数（0 表示任务不存在或已终态）
     */
    @Update("""
            UPDATE kb_async_task
               SET status = 'RUNNING',
                   processed_count = #{processedCount},
                   failed_count = #{failedCount},
                   progress_percent = #{progressPercent}
             WHERE task_id = #{taskId}
               AND status IN ('PENDING', 'RUNNING')
            """)
    int updateProgress(@Param("taskId") String taskId,
                       @Param("processedCount") int processedCount,
                       @Param("failedCount") int failedCount,
                       @Param("progressPercent") int progressPercent);

    /**
     * 结束任务（写终态）。
     *
     * @param taskId          任务ID
     * @param status          终态：SUCCESS / FAILED / CANCELLED
     * @param processedCount  已完成条目数
     * @param failedCount     失败条目数
     * @param progressPercent 进度百分比
     * @param errorSummary    异常摘要（可空）
     * @param endTime         结束时间
     * @return 影响行数
     */
    @Update("""
            UPDATE kb_async_task
               SET status = #{status},
                   processed_count = #{processedCount},
                   failed_count = #{failedCount},
                   progress_percent = #{progressPercent},
                   error_summary = #{errorSummary},
                   end_time = #{endTime}
             WHERE task_id = #{taskId}
            """)
    int finish(@Param("taskId") String taskId,
               @Param("status") String status,
               @Param("processedCount") int processedCount,
               @Param("failedCount") int failedCount,
               @Param("progressPercent") int progressPercent,
               @Param("errorSummary") String errorSummary,
               @Param("endTime") LocalDateTime endTime);

    /**
     * 取消任务（仅未结束任务；已终态时影响行数为 0，这是"取消幂等"的实现基础）。
     *
     * @param taskId  任务ID
     * @param endTime 结束时间
     * @return 影响行数（1=本次取消成功，0=任务已终态或不存在）
     */
    @Update("""
            UPDATE kb_async_task
               SET status = 'CANCELLED',
                   end_time = #{endTime}
             WHERE task_id = #{taskId}
               AND status IN ('PENDING', 'RUNNING')
            """)
    int cancel(@Param("taskId") String taskId, @Param("endTime") LocalDateTime endTime);

    /**
     * 分页查询任务（多条件筛选）。
     *
     * @param taskType  任务类型（可空）
     * @param status    状态（可空）
     * @param createBy  创建人（可空，精确匹配）
     * @param startTime 创建时间起（可空）
     * @param endTime   创建时间止（可空）
     * @param offset    偏移量
     * @param limit     条数
     * @return 任务列表（创建时间倒序）
     */
    @Select("""
            <script>
            SELECT * FROM kb_async_task
            <where>
                <if test="taskType != null and taskType != ''">AND task_type = #{taskType}</if>
                <if test="status != null and status != ''">AND status = #{status}</if>
                <if test="createBy != null and createBy != ''">AND create_by = #{createBy}</if>
                <!-- 【P2-28】按资源类型筛选：GLOBAL 表示未绑定资源（全局任务/历史任务） -->
                <if test="resourceType != null and resourceType != ''">
                    <choose>
                        <when test="resourceType == 'GLOBAL'">AND resource_type IS NULL</when>
                        <otherwise>AND resource_type = #{resourceType}</otherwise>
                    </choose>
                </if>
                <if test="startTime != null">AND create_time &gt;= #{startTime}</if>
                <if test="endTime != null">AND create_time &lt;= #{endTime}</if>
                <!-- 【P2-28】数据权限：非管理员只能看到"绑定资源在其可见知识库范围内"的任务 -->
                <if test="!adminView">
                    AND resource_id IS NOT NULL
                    AND (
                        (resource_type IN ('KB', 'VECTOR_DL') AND resource_id IN
                            <foreach collection="accessibleKbIds" item="kbId" open="(" separator="," close=")">#{kbId}</foreach>)
                        OR (resource_type = 'DOC' AND kb_id IN
                            <foreach collection="accessibleKbIds" item="kbId" open="(" separator="," close=")">#{kbId}</foreach>)
                    )
                </if>
            </where>
            ORDER BY create_time DESC, task_id DESC
            LIMIT #{offset}, #{limit}
            </script>
            """)
    List<KbAsyncTask> pageTasks(@Param("taskType") String taskType,
                                @Param("status") String status,
                                @Param("resourceType") String resourceType,
                                @Param("createBy") String createBy,
                                @Param("startTime") LocalDateTime startTime,
                                @Param("endTime") LocalDateTime endTime,
                                @Param("adminView") boolean adminView,
                                @Param("accessibleKbIds") List<Long> accessibleKbIds,
                                @Param("offset") long offset,
                                @Param("limit") long limit);

    /**
     * 统计任务条数（与 {@link #pageTasks} 条件一致）。
     *
     * @param taskType        任务类型（可空）
     * @param status          状态（可空）
     * @param createBy        创建人（可空）
     * @param startTime       创建时间起（可空）
     * @param endTime         创建时间止（可空）
     * @param adminView       【P2-28】是否管理员视角（true=不过滤资源）
     * @param accessibleKbIds 【P2-28】当前用户可见的知识库ID列表（adminView=false 时必填）
     * @return 条数
     */
    @Select("""
            <script>
            SELECT COUNT(1) FROM kb_async_task
            <where>
                <if test="taskType != null and taskType != ''">AND task_type = #{taskType}</if>
                <if test="status != null and status != ''">AND status = #{status}</if>
                <if test="createBy != null and createBy != ''">AND create_by = #{createBy}</if>
                <!-- 【P2-28】按资源类型筛选：GLOBAL 表示未绑定资源（全局任务/历史任务） -->
                <if test="resourceType != null and resourceType != ''">
                    <choose>
                        <when test="resourceType == 'GLOBAL'">AND resource_type IS NULL</when>
                        <otherwise>AND resource_type = #{resourceType}</otherwise>
                    </choose>
                </if>
                <if test="startTime != null">AND create_time &gt;= #{startTime}</if>
                <if test="endTime != null">AND create_time &lt;= #{endTime}</if>
                <!-- 【P2-28】数据权限：与 pageTasks 保持一致，保证总数与列表一致 -->
                <if test="!adminView">
                    AND resource_id IS NOT NULL
                    AND (
                        (resource_type IN ('KB', 'VECTOR_DL') AND resource_id IN
                            <foreach collection="accessibleKbIds" item="kbId" open="(" separator="," close=")">#{kbId}</foreach>)
                        OR (resource_type = 'DOC' AND kb_id IN
                            <foreach collection="accessibleKbIds" item="kbId" open="(" separator="," close=")">#{kbId}</foreach>)
                    )
                </if>
            </where>
            </script>
            """)
    long countTasks(@Param("taskType") String taskType,
                    @Param("status") String status,
                    @Param("resourceType") String resourceType,
                    @Param("createBy") String createBy,
                    @Param("startTime") LocalDateTime startTime,
                    @Param("endTime") LocalDateTime endTime,
                    @Param("adminView") boolean adminView,
                    @Param("accessibleKbIds") List<Long> accessibleKbIds);

    /**
     * 删除过期任务（分批：调用方循环调用直到返回 0）。
     *
     * @param before 时间上界（创建时间早于它视为过期）
     * @param limit  单批最多删除条数
     * @return 实际删除条数
     */
    @Delete("""
            <script>
            DELETE FROM kb_async_task
             WHERE create_time &lt; #{before}
             ORDER BY create_time ASC
             LIMIT #{limit}
            </script>
            """)
    int deleteExpired(@Param("before") LocalDateTime before, @Param("limit") int limit);

    /**
     * 【P2-29】更新任务上下文（复用 {@code doc_ids} 列承载 JSON 对象，不新增字段）。
     *
     * @param taskId  任务ID
     * @param payload 上下文 JSON
     * @return 影响行数
     */
    @Update("UPDATE kb_async_task SET doc_ids = #{payload} WHERE task_id = #{taskId}")
    int updateContext(@Param("taskId") String taskId, @Param("payload") String payload);

    /**
     * 【P2-27】扫描"疑似卡住"的任务：状态仍为 RUNNING 且创建时间早于阈值。
     *
     * <p>按创建时间判定（任务表没有 update_time 列，且本次约束不允许改任务表）；
     * 同一任务的重复提醒由消息表按"同任务 + 同标题前缀"去重，因此这里只需按创建时间升序取一批。</p>
     *
     * @param deadline 时间上界（创建时间早于它视为卡住）
     * @param limit    单次最多取多少条
     * @return 疑似卡住的任务
     */
    @Select("""
            <script>
            SELECT * FROM kb_async_task
             WHERE status = 'RUNNING' AND create_time &lt; #{deadline}
             ORDER BY create_time ASC
             LIMIT #{limit}
            </script>
            """)
    List<KbAsyncTask> selectStuckRunningTasks(@Param("deadline") LocalDateTime deadline,
                                              @Param("limit") int limit);
}
