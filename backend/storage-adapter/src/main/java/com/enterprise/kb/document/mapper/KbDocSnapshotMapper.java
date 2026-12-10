package com.enterprise.kb.document.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.enterprise.kb.document.entity.KbDocSnapshot;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 【P2-21 / P2-22】文档历史版本快照 Mapper。
 *
 * <p>与审计模块同口径：<b>不提供任何更新方法</b>，保证历史版本不可篡改。
 * 删除只有一个入口——{@code DocSnapshotCleanService} 按"过期 / 超限"规则物理删除。</p>
 *
 * <p><b>为什么这几条查询写成 SQL 而不是 LambdaQuery</b>：它们都需要"同文档内的相对判断"——
 * "我是不是该文档最新的快照"、"该文档的保留边界在哪"，用 Wrapper 表达不了（需要关联子查询），
 * 而写在 SQL 里能直接吃到 {@code uk_doc_version(doc_id, version)} 索引。</p>
 *
 * @author 企业智能知识库项目组
 */
@Mapper
public interface KbDocSnapshotMapper extends BaseMapper<KbDocSnapshot> {

    /**
     * 取某文档当前的最大版本号。
     *
     * @param docId 文档ID
     * @return 最大版本号；没有任何快照时返回 null
     */
    @Select("SELECT MAX(version) FROM kb_doc_snapshot WHERE doc_id = #{docId}")
    Integer selectMaxVersion(@Param("docId") Long docId);

    /**
     * 【P2-23】分页取"有快照的知识库ID"（keyset 分页，按 kb_id 升序）。
     *
     * <p>清理任务需要"按知识库逐个应用各自的快照策略"，因此先取出现过的 kb_id 集合。
     * 只遍历<b>有快照的知识库</b>而不是全部知识库：没有快照的库本来就没有可清理的数据，
     * 遍历它只是白扫一遍。</p>
     *
     * @param lastKbId 上一批的最大知识库ID（keyset 游标，首批传 0）
     * @param limit    本批最多取多少个
     * @return 知识库ID列表
     */
    @Select("""
            SELECT DISTINCT kb_id FROM kb_doc_snapshot
            WHERE kb_id > #{lastKbId}
            ORDER BY kb_id ASC
            LIMIT #{limit}
            """)
    List<Long> selectSnapshotKbIds(@Param("lastKbId") long lastKbId, @Param("limit") int limit);

    /**
     * 【P2-24】取某文档的"打包导出清单行"（正文只回传前 200 字符，供 index.md 的摘要列使用）。
     *
     * <p>为什么用 {@code LEFT(doc_content, 200)} 而不是直接查整列：打包导出要求
     * "逐条流式写出、不在内存里堆整包正文"，而清单又需要摘要。让数据库只回传前缀，
     * 既满足摘要需求，又不会把每个版本的完整正文都拉进内存与网络。</p>
     *
     * @param docId 文档ID
     * @param limit 最多取多少行（防止上千版本一次性铺满清单）
     * @return 清单行（按版本倒序）
     */
    @Select("""
            SELECT id, doc_id, kb_id, version, doc_title, LEFT(doc_content, 200) AS doc_content,
                   chunk_count, create_by, create_time, remark
            FROM kb_doc_snapshot
            WHERE doc_id = #{docId}
            ORDER BY version DESC
            LIMIT #{limit}
            """)
    List<KbDocSnapshot> selectExportIndexRows(@Param("docId") Long docId, @Param("limit") int limit);

    /**
     * 【P2-22 / P2-23】分页取"可过期清理"的快照ID（keyset 分页，按 id 升序）。
     *
     * <p>三个条件缺一不可：</p>
     * <ol>
     *     <li>{@code create_time < before}：已超过保留天数（保留天数由调用方按知识库策略算好）；</li>
     *     <li>{@code EXISTS(同文档 version 更大的行)}：<b>它不是该文档最新的一条快照</b>——
     *         这条子查询就是"当前文档对应的最新快照禁止删除"这一硬约束的落点；</li>
     *     <li>{@code kbId} 非空时限定知识库（P2-23 按库执行），为空时表示不限。</li>
     * </ol>
     *
     * @param kbId   知识库ID（可空：不限知识库）
     * @param before 时间上界（创建时间早于它视为过期）
     * @param lastId 上一批的最大ID（keyset 游标，首批传 0）
     * @param limit  本批最多取多少条
     * @return 快照ID列表
     */
    @Select("""
            SELECT s.id
            FROM kb_doc_snapshot s
            WHERE s.create_time < #{before}
              AND s.id > #{lastId}
              AND (#{kbId} IS NULL OR s.kb_id = #{kbId})
              AND EXISTS (SELECT 1 FROM kb_doc_snapshot n
                          WHERE n.doc_id = s.doc_id AND n.version > s.version)
            ORDER BY s.id ASC
            LIMIT #{limit}
            """)
    List<Long> selectExpiredCleanableIds(@Param("kbId") Long kbId,
                                         @Param("before") LocalDateTime before,
                                         @Param("lastId") long lastId,
                                         @Param("limit") int limit);

    /**
     * 【P2-22 / P2-23】统计"可过期清理"的条数（与 {@link #selectExpiredCleanableIds} 同条件）。
     *
     * @param kbId   知识库ID（可空：不限知识库）
     * @param before 时间上界
     * @return 条数
     */
    @Select("""
            SELECT COUNT(1)
            FROM kb_doc_snapshot s
            WHERE s.create_time < #{before}
              AND (#{kbId} IS NULL OR s.kb_id = #{kbId})
              AND EXISTS (SELECT 1 FROM kb_doc_snapshot n
                          WHERE n.doc_id = s.doc_id AND n.version > s.version)
            """)
    long countExpiredCleanable(@Param("kbId") Long kbId, @Param("before") LocalDateTime before);

    /**
     * 【P2-22 / P2-23】分页取"快照数量超限"的文档ID（keyset 分页，按 doc_id 升序）。
     *
     * @param kbId      知识库ID（可空：不限知识库）
     * @param maxCount  单文档允许的最大快照数（由调用方按知识库策略算好）
     * @param lastDocId 上一批的最大文档ID（keyset 游标，首批传 0）
     * @param limit     本批最多取多少个文档
     * @return 文档ID列表
     */
    @Select("""
            SELECT doc_id
            FROM kb_doc_snapshot
            WHERE doc_id > #{lastDocId}
              AND (#{kbId} IS NULL OR kb_id = #{kbId})
            GROUP BY doc_id
            HAVING COUNT(1) > #{maxCount}
            ORDER BY doc_id ASC
            LIMIT #{limit}
            """)
    List<Long> selectOverLimitDocIds(@Param("kbId") Long kbId,
                                     @Param("maxCount") int maxCount,
                                     @Param("lastDocId") long lastDocId,
                                     @Param("limit") int limit);

    /**
     * 【P2-22 / P2-23】统计"超限多余"条数合计（各超限文档超出 maxCount 的部分之和）。
     *
     * @param kbId     知识库ID（可空：不限知识库）
     * @param maxCount 单文档允许的最大快照数
     * @return 多余条数合计
     */
    @Select("""
            SELECT COALESCE(SUM(extra), 0) FROM (
                SELECT COUNT(1) - #{maxCount} AS extra
                FROM kb_doc_snapshot
                WHERE (#{kbId} IS NULL OR kb_id = #{kbId})
                GROUP BY doc_id
                HAVING COUNT(1) > #{maxCount}
            ) t
            """)
    long countOverLimitExtra(@Param("kbId") Long kbId, @Param("maxCount") int maxCount);

    /**
     * 【P2-22 / P2-23】统计"有快照的知识库数"。
     *
     * <p>用途：清理任务据此在审计与任务信息里说明"本次按几个知识库的策略执行"。</p>
     *
     * @return 知识库数
     */
    @Select("SELECT COUNT(DISTINCT kb_id) FROM kb_doc_snapshot")
    int countSnapshottedKnowledgeBases();

    /**
     * 【P2-22】统计"有快照的文档数"。
     *
     * <p>用途：受"最新快照永不删除"保护的快照条数就等于有快照的文档数，
     * 用于向运维解释"为什么清理后还剩这么多行"。</p>
     *
     * @return 文档数
     */
    @Select("SELECT COUNT(DISTINCT doc_id) FROM kb_doc_snapshot")
    int countSnapshottedDocuments();

    /**
     * 【P2-22】分页取某文档"应删除"的超限快照ID（keyset 分页，按 id 升序）。
     *
     * <p>删除条件是 {@code version < keptMinVersion}：{@code keptMinVersion} 是"保留最新 N 条"里
     * 最老的版本号，因此<b>最新的一条必然在边界之上、永不被删</b>。</p>
     *
     * @param docId          文档ID
     * @param keptMinVersion 保留边界版本号（小于它的都要删）
     * @param lastId         上一批的最大ID（keyset 游标，首批传 0）
     * @param limit          本批最多取多少条
     * @return 快照ID列表
     */
    @Select("""
            SELECT id FROM kb_doc_snapshot
            WHERE doc_id = #{docId}
              AND version < #{keptMinVersion}
              AND id > #{lastId}
            ORDER BY id ASC
            LIMIT #{limit}
            """)
    List<Long> selectOverLimitIds(@Param("docId") Long docId,
                                  @Param("keptMinVersion") int keptMinVersion,
                                  @Param("lastId") long lastId,
                                  @Param("limit") int limit);

    /**
     * 【P2-22】取某文档的"保留边界版本"。
     *
     * <p>返回"按版本倒序保留 keepCount 条后，被保留的最老版本号"；
     * 删除条件为 {@code version < 该值}，因此<b>最新的一条必然在其之上、永不被删</b>。</p>
     *
     * @param docId     文档ID
     * @param keepCount 保留条数（&gt;= 1）
     * @return 边界版本号；该文档快照数不超过 keepCount 时返回 null（无需清理）
     */
    @Select("""
            SELECT MIN(version) FROM (
                SELECT version FROM kb_doc_snapshot
                WHERE doc_id = #{docId}
                ORDER BY version DESC
                LIMIT #{keepCount}
            ) t
            """)
    Integer selectKeptMinVersion(@Param("docId") Long docId, @Param("keepCount") int keepCount);
}
