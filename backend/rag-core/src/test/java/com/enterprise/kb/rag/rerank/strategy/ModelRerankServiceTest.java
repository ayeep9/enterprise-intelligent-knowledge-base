package com.enterprise.kb.rag.rerank.strategy;

import com.enterprise.kb.rag.dto.RagChunk;
import com.enterprise.kb.rag.rerank.RagRerankClient;
import com.enterprise.kb.rag.rerank.RagRerankProperties;
import com.enterprise.kb.rag.rerank.RagRerankResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P3-17】模型重排单元测试：mock 模型接口、批量分批、超时降级、调用异常降级、空结果降级。
 *
 * <p>这里的重点是"失败语义"：模型重排是唯一会调用外部服务的策略，
 * 它的任何失败都必须变成<b>可被编排层识别的异常</b>（超时 → {@link RerankTimeoutException}，
 * 其余 → {@link RerankDegradedException}），而不是让检索线程跟着一起挂。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-17：模型重排")
@org.junit.jupiter.api.Tag("unit")
class ModelRerankServiceTest {

    private RagRerankClient client;

    private RagRerankProperties rerankProperties;

    private RerankProperties properties;

    private RerankExecutor executor;

    private ModelRerankService service;

    @BeforeEach
    void setUp() {
        client = mock(RagRerankClient.class);
        rerankProperties = new RagRerankProperties();
        rerankProperties.setEnabled(true);
        rerankProperties.setEndpoint("http://127.0.0.1:9999/rerank");
        rerankProperties.setModel("bge-reranker-v2-m3");

        properties = new RerankProperties();
        properties.setEnabled(true);
        properties.setStrategy("model_rerank");
        properties.setModelTimeoutMs(2000L);
        properties.setModelBatchSize(16);

        executor = new RerankExecutor();
        service = new ModelRerankService(client, rerankProperties, properties, executor);
    }

    @AfterEach
    void tearDown() {
        executor.shutdown();
    }

    /**
     * 构造一个分片。
     *
     * @param chunkId 切片ID
     * @param content 正文
     * @return 分片
     */
    private RagChunk chunk(long chunkId, String content) {
        return RagChunk.builder()
                .chunkId(chunkId)
                .chunkIndex(0)
                .docId(200L)
                .docName("doc.txt")
                .kbId(9002L)
                .kbName("测试库")
                .content(content)
                .vectorScore(0.5F)
                .keywordScore(1.0D)
                .score(0.02D)
                .build();
    }

    /**
     * 构造一条模型结果。
     *
     * @param index 候选下标
     * @param score 分数
     * @return 结果
     */
    private RagRerankResponse.Result result(int index, double score) {
        RagRerankResponse.Result item = new RagRerankResponse.Result();
        item.setIndex(index);
        item.setRelevanceScore(score);
        return item;
    }

    /**
     * 构造响应。
     *
     * @param results 结果
     * @return 响应
     */
    private RagRerankResponse response(RagRerankResponse.Result... results) {
        RagRerankResponse resp = new RagRerankResponse();
        resp.setResults(new ArrayList<>(List.of(results)));
        return resp;
    }

    @Test
    @DisplayName("endpoint 未配置：抛降级异常（不发起任何远程调用）")
    void shouldThrowWhenEndpointMissing() {
        rerankProperties.setEndpoint(null);

        assertThatThrownBy(() -> service.rerank(List.of(chunk(1L, "a")),
                AuthorizedScope.of("q", List.of(9002L))))
                .isInstanceOf(RerankDegradedException.class)
                .hasMessageContaining("endpoint");
        verify(client, times(0)).rerank(anyString(), anyList(), anyInt());
    }

    @Test
    @DisplayName("正常返回：按模型分降序，分数写入分片")
    void shouldOrderByModelScore() {
        when(client.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(response(result(1, 0.9D), result(0, 0.1D)));

        List<RagChunk> result = service.rerank(
                List.of(chunk(1L, "第一条"), chunk(2L, "第二条")),
                AuthorizedScope.of("annual leave", List.of(9002L)));

        assertThat(result).extracting(RagChunk::getChunkId).containsExactly(2L, 1L);
        assertThat(result.get(0).getScore()).isEqualTo(0.9D);
        assertThat(result.get(1).getScore()).isEqualTo(0.1D);
        // 正文与业务字段原样保留
        assertThat(result.get(0).getContent()).isEqualTo("第二条");
        assertThat(result.get(0).getKbId()).isEqualTo(9002L);
    }

    @Test
    @DisplayName("分批调用：批内下标正确映射到原候选（不会串位）")
    void shouldMapIndexPerBatch() {
        properties.setModelBatchSize(1);
        service = new ModelRerankService(client, rerankProperties, properties, executor);
        // 每批只有 1 条，服务返回的 index 恒为 0；若映射写错，两条会指向同一条候选
        when(client.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(response(result(0, 0.2D)))
                .thenReturn(response(result(0, 0.8D)));

        List<RagChunk> result = service.rerank(
                List.of(chunk(1L, "第一条"), chunk(2L, "第二条")),
                AuthorizedScope.of("annual leave", List.of(9002L)));

        assertThat(result).extracting(RagChunk::getChunkId).containsExactly(2L, 1L);
        verify(client, times(2)).rerank(anyString(), anyList(), anyInt());
    }

    @Test
    @DisplayName("超时：抛 RerankTimeoutException，且不阻塞调用线程")
    void shouldThrowTimeoutWhenModelTooSlow() {
        properties.setModelTimeoutMs(30L);
        service = new ModelRerankService(client, rerankProperties, properties, executor);
        when(client.rerank(anyString(), anyList(), anyInt())).thenAnswer(invocation -> {
            Thread.sleep(600L);
            return response(result(0, 0.5D));
        });

        long startAt = System.currentTimeMillis();
        assertThatThrownBy(() -> service.rerank(List.of(chunk(1L, "慢调用")),
                AuthorizedScope.of("q", List.of(9002L))))
                .isInstanceOf(RerankTimeoutException.class)
                .hasMessageContaining("超时");
        // 阈值 30ms，允许一定调度抖动，但必须远小于模型耗时 600ms
        assertThat(System.currentTimeMillis() - startAt).isLessThan(400L);
    }

    @Test
    @DisplayName("模型调用抛异常：包装为降级异常（不把原始异常抛给检索链路）")
    void shouldWrapClientException() {
        when(client.rerank(anyString(), anyList(), anyInt()))
                .thenThrow(new IllegalStateException("502 Bad Gateway"));

        assertThatThrownBy(() -> service.rerank(List.of(chunk(1L, "a")),
                AuthorizedScope.of("q", List.of(9002L))))
                .isInstanceOf(RerankDegradedException.class)
                .hasMessageContaining("502");
    }

    @Test
    @DisplayName("模型返回空结果：抛降级异常，由编排层回退")
    void shouldThrowWhenModelReturnsEmpty() {
        when(client.rerank(anyString(), anyList(), anyInt())).thenReturn(response());

        assertThatThrownBy(() -> service.rerank(List.of(chunk(1L, "a")),
                AuthorizedScope.of("q", List.of(9002L))))
                .isInstanceOf(RerankDegradedException.class)
                .hasMessageContaining("空结果");
    }

    @Test
    @DisplayName("空输入：直接返回空，不调用模型")
    void shouldSkipEmptyInput() {
        assertThat(service.rerank(List.of(), AuthorizedScope.of("q", List.of(9002L)))).isEmpty();
        verify(client, times(0)).rerank(any(), any(), anyInt());
    }
}
