package com.enterprise.kb.rag.hybrid;

import com.enterprise.kb.rag.dto.Bm25HitRow;
import com.enterprise.kb.rag.mapper.RagChunkBm25Mapper;
import com.enterprise.kb.vector.dto.SearchHit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P3-16】BM25 召回单元测试：查询清洗、长度门槛、脏数据过滤、异常降级。
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-16：BM25 关键词召回")
@org.junit.jupiter.api.Tag("unit")
class Bm25RetrieverTest {

    private RagChunkBm25Mapper mapper;
    private HybridRetrievalProperties properties;
    private Bm25Retriever retriever;

    @BeforeEach
    void setUp() {
        mapper = mock(RagChunkBm25Mapper.class);
        properties = new HybridRetrievalProperties();
        properties.setBm25MinQueryLength(2);
        retriever = new Bm25Retriever(mapper, properties);
    }

    /**
     * 构造一行 BM25 命中。
     *
     * @param chunkId 切片ID
     * @param score   相关度
     * @return 行对象
     */
    private Bm25HitRow row(long chunkId, double score) {
        Bm25HitRow row = new Bm25HitRow();
        row.setChunkId(chunkId);
        row.setChunkIndex(0);
        row.setDocId(10L);
        row.setKbId(20L);
        row.setDocName("handbook.pdf");
        row.setKbName("员工手册");
        row.setContent("annual leave");
        row.setCharStart(0);
        row.setCharEnd(12);
        row.setScore(score);
        return row;
    }

    @Test
    @DisplayName("查询过短（短于最小长度）直接跳过，不查库")
    void shouldSkipWhenQueryTooShort() {
        List<SearchHit> hits = retriever.search("a", List.of(1L), 10);

        assertThat(hits).isEmpty();
        verify(mapper, never()).search(anyString(), any(), anyInt());
    }

    @Test
    @DisplayName("查询为空或知识库范围为空直接跳过")
    void shouldSkipWhenQueryOrScopeBlank() {
        assertThat(retriever.search("   ", List.of(1L), 10)).isEmpty();
        assertThat(retriever.search("annual leave", List.of(), 10)).isEmpty();
        assertThat(retriever.search("annual leave", null, 10)).isEmpty();
        verify(mapper, never()).search(anyString(), any(), anyInt());
    }

    @Test
    @DisplayName("引号与换行在进库前被清洗掉，避免全文语法干扰")
    void shouldCleanQuotesAndNewlines() {
        when(mapper.search(anyString(), any(), anyInt())).thenReturn(List.of(row(1L, 1.5D)));

        retriever.search("  \"annual\nleave\"  ", List.of(1L, 2L), 10);

        verify(mapper).search(eq("annual leave"), eq(List.of(1L, 2L)), eq(10));
    }

    @Test
    @DisplayName("超长查询截断到 200 字符")
    void shouldTruncateLongQuery() {
        when(mapper.search(anyString(), any(), anyInt())).thenReturn(List.of());
        String longQuery = "annual leave ".repeat(40);

        retriever.search(longQuery, List.of(1L), 10);

        verify(mapper).search(eq(longQuery.substring(0, 200)), any(), anyInt());
    }

    @Test
    @DisplayName("相关度非正的脏数据被丢弃，正常行转换为 SearchHit")
    void shouldDropNonPositiveScore() {
        when(mapper.search(anyString(), any(), anyInt()))
                .thenReturn(List.of(row(1L, 1.5D), row(2L, 0D), row(3L, -0.2D)));

        List<SearchHit> hits = retriever.search("annual leave", List.of(1L), 10);

        assertThat(hits).hasSize(1);
        SearchHit hit = hits.get(0);
        assertThat(hit.getChunkId()).isEqualTo(1L);
        assertThat(hit.getDocId()).isEqualTo(10L);
        assertThat(hit.getKbId()).isEqualTo(20L);
        assertThat(hit.getDocName()).isEqualTo("handbook.pdf");
        assertThat(hit.getKbName()).isEqualTo("员工手册");
        assertThat(hit.getContent()).isEqualTo("annual leave");
        assertThat(hit.getChunkIndex()).isZero();
        assertThat(hit.getScore()).isEqualTo(1.5F);
        assertThat(hit.getCharStart()).isZero();
        assertThat(hit.getCharEnd()).isEqualTo(12);
    }

    @Test
    @DisplayName("全文查询抛异常时降级为空结果，不阻断检索")
    void shouldDegradeWhenMapperThrows() {
        when(mapper.search(anyString(), any(), anyInt()))
                .thenThrow(new IllegalStateException("fulltext index missing"));

        assertThat(retriever.search("annual leave", List.of(1L), 10)).isEmpty();
    }

    @Test
    @DisplayName("候选条数非正时不查库")
    void shouldSkipWhenLimitNotPositive() {
        assertThat(retriever.search("annual leave", List.of(1L), 0)).isEmpty();
        verify(mapper, never()).search(anyString(), any(), anyInt());
    }
}
