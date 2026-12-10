package com.enterprise.kb.rag.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 【P3-02】检索缓存的内容版本查询（判断"知识库内容是否变过"）。
 *
 * <p><b>为什么用内容指纹而不是写路径钩子</b>：文档新增/修改/删除/重新解析/重新向量化/
 * 快照恢复等写入口分散在多个服务里，逐个挂钩既侵入又容易漏；
 * 这里改为在缓存读取时取一次<b>极轻量的聚合指纹</b>（文档与切片的数量、最大更新时间、ID 校验和），
 * 指纹变化即视为缓存失效。好处是<b>零侵入</b>且不会漏（连人工改库都能感知），
 * 代价是每次命中多一次走索引的聚合查询（毫秒级）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Mapper
public interface RagCacheMapper {

    /**
     * 查询知识库的文档指纹。
     *
     * @param kbId 知识库ID
     * @return 形如 {@code count:maxUpdateTime:checksum} 的字符串
     */
    @Select("SELECT CONCAT(COUNT(1), ':', COALESCE(DATE_FORMAT(MAX(update_time), '%Y%m%d%H%i%s'), '0'), ':', "
            + "COALESCE(SUM(CRC32(id)), 0)) FROM kb_document WHERE kb_id = #{kbId} AND deleted = 0")
    String documentFingerprint(@Param("kbId") Long kbId);

    /**
     * 查询知识库的切片指纹。
     *
     * @param kbId 知识库ID
     * @return 形如 {@code count:maxUpdateTime:checksum} 的字符串
     */
    @Select("SELECT CONCAT(COUNT(1), ':', COALESCE(DATE_FORMAT(MAX(update_time), '%Y%m%d%H%i%s'), '0'), ':', "
            + "COALESCE(SUM(CRC32(id)), 0)) FROM kb_chunk WHERE kb_id = #{kbId}")
    String chunkFingerprint(@Param("kbId") Long kbId);

    /**
     * 批量查询多个知识库的文档指纹（用于全库检索场景）。
     *
     * @param kbIds 知识库ID列表
     * @return 每行两列：kbId 与 fingerprint
     */
    @Select("<script>SELECT kb_id AS kbId, CONCAT(COUNT(1), ':', "
            + "COALESCE(DATE_FORMAT(MAX(update_time), '%Y%m%d%H%i%s'), '0'), ':', COALESCE(SUM(CRC32(id)), 0)) AS fp "
            + "FROM kb_document WHERE deleted = 0 AND kb_id IN "
            + "<foreach collection='kbIds' item='id' open='(' separator=',' close=')'>#{id}</foreach> "
            + "GROUP BY kb_id</script>")
    List<java.util.Map<String, Object>> documentFingerprints(@Param("kbIds") List<Long> kbIds);
}
