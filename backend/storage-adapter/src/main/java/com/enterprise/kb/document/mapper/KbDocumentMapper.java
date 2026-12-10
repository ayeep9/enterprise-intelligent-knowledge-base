package com.enterprise.kb.document.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.enterprise.kb.document.entity.KbDocument;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 文档 Mapper。
 *
 * @author 企业智能知识库项目组
 */
public interface KbDocumentMapper extends BaseMapper<KbDocument> {

    /**
     * 【P2-08】统计某知识库下存活（未逻辑删除）文档的真实行数。
     *
     * <p>显式写 {@code deleted = 0}：计数重算的基准就是"真实存活行数"，
     * 不依赖任何上层约定，便于与裸 SQL 造成的历史脏数据对齐。</p>
     *
     * @param kbId 知识库ID
     * @return 存活文档行数
     */
    @Select("SELECT COUNT(1) FROM kb_document WHERE kb_id = #{kbId} AND deleted = 0")
    long countAliveByKbId(@Param("kbId") Long kbId);

    /**
     * 【P2-12】统计某知识库下已逻辑删除的文档行数（回收站详情展示"文档状态"）。
     *
     * @param kbId 知识库ID
     * @return 已删除文档行数
     */
    @Select("SELECT COUNT(1) FROM kb_document WHERE kb_id = #{kbId} AND deleted = 1")
    long countDeletedByKbId(@Param("kbId") Long kbId);

    /**
     * 【P2-12】永久物理删除某知识库下的全部文档元数据（含已逻辑删除的行）。
     *
     * <p>刻意使用原生 DELETE（而非 MP 逻辑删除）：回收站"永久删除"要求真正移除元数据。
     * <b>不删除 MinIO 文件与 Milvus 向量</b>，也不删除 {@code kb_chunk}
     * （切片属向量侧元数据，与向量数据保持一致保留，便于后续按需清理）。</p>
     *
     * @param kbId 知识库ID
     * @return 影响行数
     */
    @Delete("DELETE FROM kb_document WHERE kb_id = #{kbId}")
    int purgeByKbId(@Param("kbId") Long kbId);

    // ------------------------------------------------------------------
    // 【P2-13】文档回收站：显式 SQL 绕过逻辑删除过滤
    // 【P6-02/D7】新增 delete_time 列后，"删除时间"取 delete_time（软删除时间基准），
    //      不再用 update_time 近似——update_time 会被任意后续更新刷新。
    // ------------------------------------------------------------------

    /**
     * 【P6-02/D7】软删除文档：打标记 + 记录软删除时间，<b>不动</b>对象存储与切片。
     *
     * <p>刻意不用 MyBatis-Plus 的 {@code deleteById}：它只会写 {@code deleted = 1}，
     * 不会写 {@code delete_time}，回收站保留期就没有可靠起点。这里显式一条 UPDATE，
     * 同时刷新 {@code update_time}，语义是"此刻被删除"。</p>
     *
     * @param id 文档ID
     * @return 影响行数（已删除或不存在时为 0，调用方按幂等处理）
     */
    @Update("UPDATE kb_document SET deleted = 1, delete_time = NOW(), update_time = NOW() "
            + "WHERE id = #{id} AND deleted = 0")
    int softDeleteById(@Param("id") Long id);

    /**
     * 查回收站中的单个文档。
     *
     * @param id 文档ID
     * @return 已逻辑删除的文档；不存在返回 null
     */
    @Select("SELECT * FROM kb_document WHERE id = #{id} AND deleted = 1")
    KbDocument selectDeletedById(@Param("id") Long id);

    /**
     * 分页查询回收站文档（知识库、名称模糊、创建时间范围、删除时间范围）。
     *
     * <p>【P6-03 任务 1.3】新增 {@code deleteTimeStart/deleteTimeEnd}：运维要按"删除时间"
     * 筛选（例如"上周清理失败的那批"），而 {@code startTime/endTime} 过滤的是创建时间，
     * 两者语义不能混用。删除时间过滤基于 {@code delete_time}，历史行未回填时自然不命中。</p>
     *
     * @param kbId            知识库ID（可空）
     * @param fileName        名称关键字（可空）
     * @param startTime       创建时间起（可空）
     * @param endTime         创建时间止（可空）
     * @param deleteTimeStart 删除时间起（可空）
     * @param deleteTimeEnd   删除时间止（可空）
     * @param offset          偏移量
     * @param size            每页条数
     * @return 列表（按软删除时间倒序）
     */
    @Select("<script>SELECT * FROM kb_document WHERE deleted = 1"
            + "<if test='kbId != null'> AND kb_id = #{kbId}</if>"
            + "<if test='fileName != null and fileName != \"\"'> AND file_name LIKE CONCAT('%', #{fileName}, '%')</if>"
            + "<if test='startTime != null'> AND create_time &gt;= #{startTime}</if>"
            + "<if test='endTime != null'> AND create_time &lt;= #{endTime}</if>"
            + "<if test='deleteTimeStart != null'> AND delete_time &gt;= #{deleteTimeStart}</if>"
            + "<if test='deleteTimeEnd != null'> AND delete_time &lt;= #{deleteTimeEnd}</if>"
            + " ORDER BY delete_time DESC, id DESC LIMIT #{offset}, #{size}</script>")
    List<KbDocument> pageDeleted(@Param("kbId") Long kbId,
                                 @Param("fileName") String fileName,
                                 @Param("startTime") LocalDateTime startTime,
                                 @Param("endTime") LocalDateTime endTime,
                                 @Param("deleteTimeStart") LocalDateTime deleteTimeStart,
                                 @Param("deleteTimeEnd") LocalDateTime deleteTimeEnd,
                                 @Param("offset") long offset,
                                 @Param("size") long size);

    /**
     * 统计回收站文档数量（条件同 {@link #pageDeleted}）。
     *
     * @param kbId            知识库ID（可空）
     * @param fileName        名称关键字（可空）
     * @param startTime       创建时间起（可空）
     * @param endTime         创建时间止（可空）
     * @param deleteTimeStart 删除时间起（可空）
     * @param deleteTimeEnd   删除时间止（可空）
     * @return 总数
     */
    @Select("<script>SELECT COUNT(1) FROM kb_document WHERE deleted = 1"
            + "<if test='kbId != null'> AND kb_id = #{kbId}</if>"
            + "<if test='fileName != null and fileName != \"\"'> AND file_name LIKE CONCAT('%', #{fileName}, '%')</if>"
            + "<if test='startTime != null'> AND create_time &gt;= #{startTime}</if>"
            + "<if test='endTime != null'> AND create_time &lt;= #{endTime}</if>"
            + "<if test='deleteTimeStart != null'> AND delete_time &gt;= #{deleteTimeStart}</if>"
            + "<if test='deleteTimeEnd != null'> AND delete_time &lt;= #{deleteTimeEnd}</if></script>")
    long countDeleted(@Param("kbId") Long kbId,
                      @Param("fileName") String fileName,
                      @Param("startTime") LocalDateTime startTime,
                      @Param("endTime") LocalDateTime endTime,
                      @Param("deleteTimeStart") LocalDateTime deleteTimeStart,
                      @Param("deleteTimeEnd") LocalDateTime deleteTimeEnd);

    /**
     * 恢复文档（仅回收站内可恢复；{@code deleted} 已为 0 时影响行数为 0 → 幂等）。
     *
     * <p>{@code alive_file_md5} 是生成列，恢复后自动重算；若同库已有存活同名文件（同 md5），
     * 会触发唯一键冲突，由服务层翻译为明确业务提示。</p>
     *
     * <p>【P6-02/D7】恢复必须同时清空 {@code delete_time}：否则该文档仍会被
     * "回收站保留期清理"判定为过期数据，恢复后又被删掉。</p>
     *
     * @param id 文档ID
     * @return 影响行数
     */
    @Update("UPDATE kb_document SET deleted = 0, delete_time = NULL, update_time = NOW() "
            + "WHERE id = #{id} AND deleted = 1")
    int restoreDeleted(@Param("id") Long id);

    /**
     * 永久物理删除文档元数据（<b>只允许删回收站内的记录</b>）。
     *
     * <p>刻意使用原生 DELETE。调用方（回收站永久删除 / 保留期清理任务）负责
     * 先清理对象存储、切片与向量，再删元数据行。</p>
     *
     * @param id 文档ID
     * @return 影响行数
     */
    @Delete("DELETE FROM kb_document WHERE id = #{id} AND deleted = 1")
    int purgeDeleted(@Param("id") Long id);

    /**
     * 【P6-02/D7】回收站当前总条数（运维查询接口用）。
     *
     * @return 已逻辑删除文档行数
     */
    @Select("SELECT COUNT(1) FROM kb_document WHERE deleted = 1")
    long countAllDeleted();

    /**
     * 【P6-02/D7】统计已超过保留期、待物理清理的回收站文档数。
     *
     * <p>只统计 {@code delete_time} 非空的行：迁移前的历史行若没有回填时间，
     * 不参与自动清理，避免把"时间未知"的数据直接删掉。</p>
     *
     * @param cutoff 过期时间点（delete_time &lt; cutoff 视为过期）
     * @return 待清理条数
     */
    @Select("SELECT COUNT(1) FROM kb_document WHERE deleted = 1 "
            + "AND delete_time IS NOT NULL AND delete_time < #{cutoff}")
    long countExpired(@Param("cutoff") LocalDateTime cutoff);

    /**
     * 【P6-02/D7】分页查询已过期回收站文档（按软删除时间升序，先删最早过期的）。
     *
     * @param cutoff 过期时间点
     * @param limit  单轮上限
     * @return 过期文档列表
     */
    @Select("SELECT * FROM kb_document WHERE deleted = 1 "
            + "AND delete_time IS NOT NULL AND delete_time < #{cutoff} "
            + "ORDER BY delete_time, id LIMIT #{limit}")
    List<KbDocument> pageExpired(@Param("cutoff") LocalDateTime cutoff, @Param("limit") int limit);
}
