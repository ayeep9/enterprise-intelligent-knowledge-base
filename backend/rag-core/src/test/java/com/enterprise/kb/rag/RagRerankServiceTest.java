package com.enterprise.kb.rag;

import com.enterprise.kb.rag.dto.RagChunk;
import com.enterprise.kb.rag.rerank.RagRerankClient;
import com.enterprise.kb.rag.rerank.RagRerankConfig;
import com.enterprise.kb.rag.rerank.RagRerankConfigStore;
import com.enterprise.kb.rag.rerank.RagRerankProperties;
import com.enterprise.kb.rag.rerank.RagRerankResponse;
import com.enterprise.kb.rag.service.RagRerankService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P3-03】重排服务单元测试：双开关、成功重排取 topN、异常降级、配置指纹。
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-03：RAG 重排服务")
@org.junit.jupiter.api.Tag("unit")
class RagRerankServiceTest {

    private static final long KB_ID = 9701L;

    private RagRerankProperties properties;
    private RagRerankConfigStore store;
    private RagRerankClient client;
    private RagRerankService service;

    @BeforeEach
    void setUp() {
        properties = new RagRerankProperties();
        properties.setEnabled(true);
        properties.setEndpoint("http://127.0.0.1:9999/rerank");
        properties.setTopN(2);
        properties.setCandidateTopN(3);
        store = mock(RagRerankConfigStore.class);
        client = mock(RagRerankClient.class);
        service = new RagRerankService(properties, store, client);
        when(store.get(any())).thenReturn(Optional.empty());
    }

    /**
     * 构造分片。
     *
     * @param id    分片ID
     * @param score 分数
     * @param text  正文
     * @return 分片
     */
    private RagChunk chunk(long id, double score, String text) {
        return RagChunk.builder().chunkId(id).docId(id * 10).kbId(KB_ID).score(score).content(text).build();
    }

    /**
     * 构造重排响应。
     *
     * @param pairs 下标与分数
     * @return 响应
     */
    private RagRerankResponse response(int[][] pairs) {
        RagRerankResponse res = new RagRerankResponse();
        res.setResults(java.util.Arrays.stream(pairs).map(pair -> {
            RagRerankResponse.Result result = new RagRerankResponse.Result();
            result.setIndex(pair[0]);
            result.setRelevanceScore(pair[1] / 100.0);
            return result;
        }).toList());
        return res;
    }

    @Test
    @DisplayName("TC-R1：全局开关关闭 → 直接跳过（不调用远程服务），行为与基线一致")
    void globalSwitchOffShouldSkip() {
        properties.setEnabled(false);
        List<RagChunk> chunks = List.of(chunk(1, 0.9, "年假"), chunk(2, 0.8, "事假"));

        RagRerankService.RerankOutcome outcome = service.rerank("年假有几天", chunks, KB_ID);

        assertThat(outcome.status()).isEqualTo(RagRerankService.STATUS_SKIP);
        assertThat(outcome.chunks()).isEqualTo(chunks);
        assertThat(service.enabledFor(KB_ID)).isFalse();
        verify(client, never()).rerank(anyString(), any(), anyInt());
    }

    @Test
    @DisplayName("TC-R2：知识库单独关闭 → 该库跳过重排（全局仍开启）")
    void kbSwitchOffShouldSkip() {
        when(store.get(KB_ID)).thenReturn(Optional.of(RagRerankConfig.builder().enabled(false).topN(0).build()));
        List<RagChunk> chunks = List.of(chunk(1, 0.9, "年假"));

        RagRerankService.RerankOutcome outcome = service.rerank("年假有几天", chunks, KB_ID);

        assertThat(outcome.status()).isEqualTo(RagRerankService.STATUS_SKIP);
        assertThat(service.enabledFor(KB_ID)).isFalse();
        verify(client, never()).rerank(anyString(), any(), anyInt());
    }

    @Test
    @DisplayName("TC-R3：开启重排 → 调用远程服务并按分数重排后取知识库 topN")
    void shouldRerankAndApplyTopN() {
        when(store.get(KB_ID)).thenReturn(Optional.of(RagRerankConfig.builder().enabled(true).topN(2).build()));
        when(client.rerank(anyString(), any(), anyInt())).thenReturn(response(new int[][]{{2, 95}, {0, 60}, {1, 30}}));
        List<RagChunk> chunks = List.of(chunk(11, 0.9, "A"), chunk(22, 0.8, "B"), chunk(33, 0.7, "C"));

        RagRerankService.RerankOutcome outcome = service.rerank("年假有几天", chunks, KB_ID);

        assertThat(outcome.status()).isEqualTo(RagRerankService.STATUS_SUCCESS);
        assertThat(outcome.chunks()).hasSize(2);
        assertThat(outcome.chunks().get(0).getChunkId()).as("重排后第一名为原第 3 条").isEqualTo(33L);
        assertThat(outcome.chunks().get(0).getScore()).isEqualTo(0.95);
        assertThat(outcome.beforeScores()).hasSize(3);
        assertThat(outcome.afterScores()).hasSize(3);
    }

    @Test
    @DisplayName("TC-R4：远程服务异常 → 降级为原始召回顺序并标记 fail（不中断链路）")
    void shouldDegradeOnFailure() {
        when(client.rerank(anyString(), any(), anyInt())).thenThrow(new RuntimeException("connect timed out"));
        List<RagChunk> chunks = List.of(chunk(11, 0.9, "A"), chunk(22, 0.8, "B"));

        RagRerankService.RerankOutcome outcome = service.rerank("年假有几天", chunks, KB_ID);

        assertThat(outcome.status()).isEqualTo(RagRerankService.STATUS_FAIL);
        assertThat(outcome.chunks()).as("降级后使用原始分片").isEqualTo(chunks);
        assertThat(outcome.reason()).contains("connect timed out");
    }

    @Test
    @DisplayName("TC-R5：重排配置指纹随知识库配置变化（缓存 key 联动失效）")
    void fingerprintShouldChangeWithKbConfig() {
        String before = service.configFingerprint(List.of(KB_ID));
        when(store.get(KB_ID)).thenReturn(Optional.of(RagRerankConfig.builder().enabled(true).topN(9).build()));
        String after = service.configFingerprint(List.of(KB_ID));

        assertThat(after).isNotEqualTo(before).hasSize(16);
    }
}
