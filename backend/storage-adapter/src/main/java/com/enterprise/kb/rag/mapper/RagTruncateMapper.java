package com.enterprise.kb.rag.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.Map;

/**
 * 【P3-05】裁剪所需的文档时效查询（recency 策略用）。
 *
 * <p>只读、按主键集合走索引；不新增表、不新增字段。</p>
 *
 * @author 企业智能知识库项目组
 */
@Mapper
public interface RagTruncateMapper {

    /**
     * 查询文档的最近更新时间（用于"优先保留文档最新分片"）。
     *
     * @param docIds 文档ID列表
     * @return 每行两列：docId 与 updatedAt（yyyyMMddHHmmss 字符串，可比较）
     */
    @Select("<script>SELECT id AS docId, COALESCE(DATE_FORMAT(update_time, '%Y%m%d%H%i%s'), '0') AS updatedAt "
            + "FROM kb_document WHERE id IN "
            + "<foreach collection='docIds' item='id' open='(' separator=',' close=')'>#{id}</foreach></script>")
    List<Map<String, Object>> docUpdatedAt(@Param("docIds") List<Long> docIds);
}
