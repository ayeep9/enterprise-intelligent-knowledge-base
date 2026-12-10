package com.enterprise.kb.document.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.enterprise.kb.document.entity.KbChunk;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * 文档切片 Mapper。
 *
 * @author 企业智能知识库项目组
 */
public interface KbChunkMapper extends BaseMapper<KbChunk> {

    /**
     * 批量 UPSERT（多值 INSERT + {@code ON DUPLICATE KEY UPDATE}）。
     *
     * <p><b>为什么用 UPSERT 而不是纯 INSERT</b>：唯一键 {@code uk_chunk_doc_index(doc_id, chunk_index)}
     * 在"先删旧切片、再写新切片"的语义下本不该冲突，但并发/重试场景里一旦产生同键写入，
     * 纯 INSERT 会直接抛唯一键冲突把整批打回失败；UPSERT 则把这种写入变成"覆盖为最新内容"，
     * 天然幂等——重复解析、重复落库的结果都一致。</p>
     *
     * <p><b>为什么不用 {@code VALUES(col)}</b>：MySQL 8.0.20 起该写法已废弃，
     * 每次执行都会产生一条 1287 告警（实测确认），会污染数据库错误日志。
     * 这里使用官方推荐的行别名写法 {@code ... AS new ON DUPLICATE KEY UPDATE x = new.x}，
     * 因此要求 <b>MySQL ≥ 8.0.19</b>（本项目本地 8.0.28 / 容器 8.0.46 均满足）。</p>
     *
     * <p><b>更新列的选择</b>：只更新业务内容列与 {@code update_time/update_by}——
     * 冲突键 {@code doc_id/chunk_index} 无需更新；{@code id}（雪花主键）保持库中已有值，
     * 因为向量库以切片 ID 为主键，换 ID 会让向量变成孤儿；
     * {@code create_time/create_by} 保留首次创建语义。</p>
     *
     * <p>调用前必须自行填好 {@code id} 与审计字段：本方法绕过了 MyBatis-Plus 的
     * {@code insert} 路径，框架的雪花 ID 生成与 {@code MetaObjectHandler} 审计填充不会自动生效。</p>
     *
     * @param chunks 本批切片（不可为空）
     * @return 影响行数（新增行按 1 计，被更新的行按 2 计，MySQL 语义）
     */
    @Insert("<script>"
            + "INSERT INTO kb_chunk (id, doc_id, kb_id, chunk_index, content, content_length, "
            + "char_start, char_end, token_count, vector_status, create_time, update_time, create_by, update_by) VALUES "
            + "<foreach collection='chunks' item='chunk' separator=','>"
            + "(#{chunk.id}, #{chunk.docId}, #{chunk.kbId}, #{chunk.chunkIndex}, #{chunk.content}, "
            + "#{chunk.contentLength}, #{chunk.charStart}, #{chunk.charEnd}, #{chunk.tokenCount}, "
            + "#{chunk.vectorStatus}, #{chunk.createTime}, #{chunk.updateTime}, "
            + "#{chunk.createBy}, #{chunk.updateBy})"
            + "</foreach> AS new "
            + "ON DUPLICATE KEY UPDATE "
            + "content = new.content, "
            + "content_length = new.content_length, "
            + "char_start = new.char_start, "
            + "char_end = new.char_end, "
            + "token_count = new.token_count, "
            + "vector_status = new.vector_status, "
            + "update_time = new.update_time, "
            + "update_by = new.update_by"
            + "</script>")
    int upsertBatch(@Param("chunks") List<KbChunk> chunks);

    /**
     * 查询孤儿分片：切片仍在，但对应文档行<b>已被物理删除</b>。
     *
     * <p><b>为什么不再把 {@code d.deleted = 1} 当成孤儿</b>（P6-02/D7）：文档删除改为
     * 软删除后，回收站里的文档需要保留切片，恢复时才能重建向量。若仍按
     * {@code d.deleted = 0} 连接，向量一致性巡检会把回收站文档的切片当孤儿删掉，
     * 恢复出来又变成空壳。回收站过期后的物理清理由 {@code DocRecyclePurgeJob}
     * 负责（删切片 + 删向量 + 删元数据），不依赖本巡检。</p>
     *
     * <p>该查询只用于向量一致性巡检（{@code VectorGarbageCollectService}），
     * 不影响任何业务读写路径。</p>
     *
     * @param limit 单轮上限，避免一次扫描拖垮数据库
     * @return 孤儿分片列表（按 ID 升序，便于稳定分批）
     */
    @Select("""
            SELECT c.* FROM kb_chunk c
              LEFT JOIN kb_document d ON d.id = c.doc_id
             WHERE d.id IS NULL
             ORDER BY c.id
             LIMIT #{limit}
            """)
    List<KbChunk> selectOrphanChunks(@Param("limit") int limit);

    /**
     * 【P6-02/D7】把某文档的全部切片向量状态重置为待向量化。
     *
     * <p>回收站恢复时调用：删除文档时 Milvus 向量已清理，切片文本仍然保留，
     * 重置状态后由 {@code VectorizationWorker} 用原切片文本重建向量，
     * 避免为恢复再解析一次文件（也不需要 MinIO 对象往返）。</p>
     *
     * @param docId 文档ID
     * @return 影响行数
     */
    @Update("UPDATE kb_chunk SET vector_status = 0, update_time = NOW() WHERE doc_id = #{docId}")
    int resetVectorStatusByDocId(@Param("docId") Long docId);

    /**
     * 【P6-02/D7】物理删除某文档的全部切片，供回收站过期清理使用。
     *
     * @param docId 文档ID
     * @return 影响行数
     */
    @Delete("DELETE FROM kb_chunk WHERE doc_id = #{docId}")
    int deleteByDocId(@Param("docId") Long docId);
}
