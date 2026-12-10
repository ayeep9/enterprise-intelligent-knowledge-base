package com.enterprise.kb.knowledgebase.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.enterprise.kb.knowledgebase.entity.KnowledgeBase;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 知识库 Mapper。
 *
 * @author 企业智能知识库项目组
 */
public interface KnowledgeBaseMapper extends BaseMapper<KnowledgeBase> {

    /**
     * 【P2-07】按增量更新文档计数（差值落库，用于计数异步化同步任务）。
     *
     * <p>刻意不更新 {@code update_time}：该字段决定知识库列表排序，
     * 计数同步属于后台维护动作，不应把知识库顶到列表最前面。</p>
     *
     * @param kbId  知识库ID
     * @param delta 增量（可正可负）
     * @return 影响行数
     */
    @Update("UPDATE kb_knowledge_base SET doc_count = GREATEST(doc_count + #{delta}, 0) "
            + "WHERE id = #{kbId} AND deleted = 0")
    int applyDocCountDelta(@Param("kbId") Long kbId, @Param("delta") long delta);

    /**
     * 【P2-08】按绝对值覆盖文档计数（计数重算修复用）。
     *
     * <p>与差值更新不同，重算以 {@code kb_document} 存活行数为准直接覆盖，
     * 用于修复"裸 SQL 物理删除绕过计数递减"造成的历史脏数据。
     * 同样不更新 {@code update_time}。</p>
     *
     * @param kbId  知识库ID
     * @param value 真实存活文档行数
     * @return 影响行数
     */
    @Update("UPDATE kb_knowledge_base SET doc_count = #{value} WHERE id = #{kbId} AND deleted = 0")
    int applyDocCountAbsolute(@Param("kbId") Long kbId, @Param("value") long value);

    // ------------------------------------------------------------------
    // 【P2-12】回收站：显式 SQL 绕过逻辑删除过滤（MP 默认只查 deleted = 0）
    // ------------------------------------------------------------------

    /**
     * 查回收站中的单个知识库。
     *
     * @param id 知识库ID
     * @return 已逻辑删除的知识库；不存在返回 null
     */
    @Select("SELECT * FROM kb_knowledge_base WHERE id = #{id} AND deleted = 1")
    KnowledgeBase selectDeletedById(@Param("id") Long id);

    /**
     * 分页查询回收站知识库（名称模糊 + 创建时间范围，按删除时间倒序）。
     *
     * @param name      名称关键字（可空）
     * @param startTime 创建时间起（可空）
     * @param endTime   创建时间止（可空）
     * @param offset    偏移量
     * @param size      每页条数
     * @return 列表
     */
    @Select("<script>SELECT * FROM kb_knowledge_base WHERE deleted = 1"
            + "<if test='name != null and name != \"\"'> AND name LIKE CONCAT('%', #{name}, '%')</if>"
            + "<if test='startTime != null'> AND create_time &gt;= #{startTime}</if>"
            + "<if test='endTime != null'> AND create_time &lt;= #{endTime}</if>"
            + " ORDER BY delete_time DESC, id DESC LIMIT #{offset}, #{size}</script>")
    List<KnowledgeBase> pageDeleted(@Param("name") String name,
                                    @Param("startTime") LocalDateTime startTime,
                                    @Param("endTime") LocalDateTime endTime,
                                    @Param("offset") long offset,
                                    @Param("size") long size);

    /**
     * 统计回收站知识库数量（条件同 {@link #pageDeleted}）。
     *
     * @param name      名称关键字（可空）
     * @param startTime 创建时间起（可空）
     * @param endTime   创建时间止（可空）
     * @return 总数
     */
    @Select("<script>SELECT COUNT(1) FROM kb_knowledge_base WHERE deleted = 1"
            + "<if test='name != null and name != \"\"'> AND name LIKE CONCAT('%', #{name}, '%')</if>"
            + "<if test='startTime != null'> AND create_time &gt;= #{startTime}</if>"
            + "<if test='endTime != null'> AND create_time &lt;= #{endTime}</if></script>")
    long countDeleted(@Param("name") String name,
                      @Param("startTime") LocalDateTime startTime,
                      @Param("endTime") LocalDateTime endTime);

    /**
     * 恢复（仅回收站内记录可恢复；{@code deleted} 已为 0 时影响行数为 0 → 天然幂等）。
     *
     * <p>{@code alive_name} 是生成列，恢复后自动重算；若存活库已占用同名，
     * 将触发唯一键冲突，由服务层翻译为 30013（知识库名称已存在）。</p>
     *
     * @param id 知识库ID
     * @return 影响行数
     */
    @Update("UPDATE kb_knowledge_base SET deleted = 0, delete_time = NULL WHERE id = #{id} AND deleted = 1")
    int restoreDeleted(@Param("id") Long id);

    /**
     * 永久物理删除知识库行（<b>只允许删回收站内的记录</b>，正常状态知识库删不动）。
     *
     * @param id 知识库ID
     * @return 影响行数
     */
    @Delete("DELETE FROM kb_knowledge_base WHERE id = #{id} AND deleted = 1")
    int purgeDeleted(@Param("id") Long id);

    /**
     * 永久物理删除知识库成员关系（回收站清理的一部分）。
     *
     * @param kbId 知识库ID
     * @return 影响行数
     */
    @Delete("DELETE FROM kb_member WHERE kb_id = #{kbId}")
    int purgeMembers(@Param("kbId") Long kbId);
}
