package com.enterprise.kb.rag.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 【P3-20】缓存预热用的高频 query 查询。
 *
 * <p>只读历史表，不新增表、不改表结构：按"知识库 + 时间窗 + 成功状态"聚合出最常被问的
 * query，作为预热的候选集合。</p>
 *
 * @author 企业智能知识库项目组
 */
@Mapper
public interface RagCacheWarmupMapper {

    /**
     * 查询某个知识库近段时间的高频 query。
     *
     * <p>用 {@code JSON_CONTAINS} 判断历史记录的 kb_ids 是否包含目标库；
     * 历史表里 kb_ids 是 JSON 数组字符串（P3-08 约定），脏数据用 {@code JSON_VALID} 过滤。</p>
     *
     * @param kbId  知识库 ID
     * @param since 起始时间
     * @param limit 条数上限
     * @return 高频 query 列表（按出现次数降序）
     */
    @Select("""
            <script>
            SELECT h.query_text AS query_text
            FROM kb_rag_query_history h
            WHERE h.status = 'success'
              AND h.query_text IS NOT NULL
              AND h.create_time &gt;= #{since}
              AND h.kb_ids IS NOT NULL
              AND JSON_VALID(h.kb_ids)
              AND JSON_TYPE(h.kb_ids) = 'ARRAY'
              AND JSON_CONTAINS(h.kb_ids, CAST(#{kbId} AS JSON))
            GROUP BY h.query_text
            ORDER BY COUNT(*) DESC, MAX(h.create_time) DESC
            LIMIT #{limit}
            </script>
            """)
    List<String> selectHotQueries(@Param("kbId") Long kbId,
                                  @Param("since") LocalDateTime since,
                                  @Param("limit") int limit);

    /**
     * 【P3-21】查询全部知识库近段时间的成功 query（布隆过滤器重建数据源）。
     *
     * <p>与 {@link #selectHotQueries} 的区别：不限定单一知识库，按全局出现次数取前 N 条，
     * 用于恢复"近期确实被检索过"的 query 集合——布隆只拿它做"一定不存在"的判定。</p>
     *
     * @param since 起始时间
     * @param limit 条数上限
     * @return query 列表（按出现次数降序）
     */
    @Select("""
            <script>
            SELECT h.query_text AS query_text
            FROM kb_rag_query_history h
            WHERE h.status = 'success'
              AND h.query_text IS NOT NULL
              AND h.create_time &gt;= #{since}
              AND h.kb_ids IS NOT NULL
              AND JSON_VALID(h.kb_ids)
              AND JSON_TYPE(h.kb_ids) = 'ARRAY'
            GROUP BY h.query_text
            ORDER BY COUNT(*) DESC, MAX(h.create_time) DESC
            LIMIT #{limit}
            </script>
            """)
    List<String> selectRecentSuccessQueries(@Param("since") LocalDateTime since,
                                            @Param("limit") int limit);
}
