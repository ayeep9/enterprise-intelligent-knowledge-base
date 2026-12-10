package com.enterprise.kb.rag.hybrid;

import com.enterprise.kb.rag.dto.Bm25HitRow;
import com.enterprise.kb.rag.mapper.RagChunkBm25Mapper;
import com.enterprise.kb.vector.dto.SearchHit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 【P3-16】BM25 关键词召回（MySQL 原生全文索引，零新增中间件）。
 *
 * <p><b>失败即降级</b>：本类<b>不向上抛异常</b>。全文索引缺失、SQL 超时、语法错误
 * 都只会让关键词一路返回空结果，向量一路照常工作——这是"埋点/可选链路异常不得阻断检索"
 * 这条约束在召回层的落点。</p>
 *
 * <p><b>查询清洗</b>：自然语言模式虽然不吃 {@code + - *} 这类语法符，但英文双引号在
 * MySQL 里是短语操作符，用户输入 {@code "离职流程"} 会被当成短语，不做清洗会让同一句查询
 * 在不同输入法下表现不一致。因此统一去掉引号、压缩空白、截断到
 * {@value #QUERY_MAX_LENGTH} 字符。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class Bm25Retriever {

    /** 查询串最大长度（全文检索对超长查询既慢又没有收益） */
    private static final int QUERY_MAX_LENGTH = 200;

    private final RagChunkBm25Mapper bm25Mapper;

    private final HybridRetrievalProperties properties;

    /**
     * 执行 BM25 召回。
     *
     * @param query 查询文本
     * @param kbIds 知识库范围（已按权限裁剪）
     * @param limit 返回条数上限
     * @return 按相关度降序的命中（失败、查询过短、范围为空时返回空列表）
     */
    public List<SearchHit> search(String query, List<Long> kbIds, int limit) {
        String cleaned = clean(query);
        if (cleaned.length() < Math.max(1, properties.getBm25MinQueryLength())
                || kbIds == null || kbIds.isEmpty() || limit <= 0) {
            return List.of();
        }
        try {
            List<Bm25HitRow> rows = bm25Mapper.search(cleaned, kbIds, limit);
            if (rows == null || rows.isEmpty()) {
                return List.of();
            }
            List<SearchHit> hits = new ArrayList<>(rows.size());
            for (Bm25HitRow row : rows) {
                if (row == null || row.getChunkId() == null) {
                    continue;
                }
                double score = row.getScore() == null ? 0D : row.getScore();
                // 相关度为 0 说明只是"扫到了"而非"命中"，不占候选名额
                if (score <= 0D) {
                    continue;
                }
                hits.add(SearchHit.builder()
                        .chunkId(row.getChunkId())
                        .chunkIndex(row.getChunkIndex())
                        .score((float) score)
                        .content(row.getContent())
                        .charStart(row.getCharStart())
                        .charEnd(row.getCharEnd())
                        .docId(row.getDocId())
                        .docName(row.getDocName())
                        .kbId(row.getKbId())
                        .kbName(row.getKbName())
                        .build());
            }
            return hits;
        } catch (Exception ex) {
            // 全文索引缺失 / SQL 异常 / 连接抖动：降级为空，绝不阻断向量一路
            log.warn("【P3-16】BM25 召回失败，降级为空结果 | 查询长度={} | 库数={} | 原因={}",
                    cleaned.length(), kbIds.size(), ex.getMessage());
            return List.of();
        }
    }

    /**
     * 清洗查询串：去引号、压缩空白、截断。
     *
     * @param query 原始查询
     * @return 清洗后的查询（可能为空串）
     */
    String clean(String query) {
        if (query == null) {
            return "";
        }
        String value = query.replace('"', ' ').replace('\'', ' ').replace('\n', ' ').replace('\r', ' ')
                .replaceAll("\\s+", " ")
                .trim();
        if (value.length() > QUERY_MAX_LENGTH) {
            value = value.substring(0, QUERY_MAX_LENGTH);
        }
        return value;
    }
}
