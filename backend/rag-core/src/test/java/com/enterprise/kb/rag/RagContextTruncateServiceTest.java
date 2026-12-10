package com.enterprise.kb.rag;

import com.enterprise.kb.rag.dto.RagChunk;
import com.enterprise.kb.rag.mapper.RagTruncateMapper;
import com.enterprise.kb.rag.service.RagContextTruncateService;
import com.enterprise.kb.rag.truncate.RagTruncateConfig;
import com.enterprise.kb.rag.truncate.RagTruncateConfigStore;
import com.enterprise.kb.rag.truncate.RagTruncateProperties;
import com.enterprise.kb.rag.truncate.RagTruncateStrategy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 【P3-05】上下文裁剪服务单元测试：双开关、两种优先级策略、token 累加裁剪、异常降级、配置指纹。
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-05：RAG 上下文裁剪服务")
@org.junit.jupiter.api.Tag("unit")
class RagContextTruncateServiceTest {

    private static final long KB_ID = 9901L;

    private RagTruncateProperties properties;
    private RagTruncateConfigStore store;
    private RagTruncateMapper mapper;
    private RagContextTruncateService service;

    @BeforeEach
    void setUp() {
        properties = new RagTruncateProperties();
        properties.setEnabled(true);
        properties.setMaxContextTokens(100);
        properties.setReserveAnswerTokens(20);
        properties.setStrategy(RagTruncateStrategy.SCORE);
        store = mock(RagTruncateConfigStore.class);
        mapper = mock(RagTruncateMapper.class);
        service = new RagContextTruncateService(properties, store, mapper);
        when(store.get(any())).thenReturn(Optional.empty());
        when(mapper.docUpdatedAt(any())).thenReturn(new ArrayList<>());
    }

    /**
     * 构造分片（内容长度决定 token 估算：中日韩 1 token/字）。
     *
     * @param id    分片ID
     * @param docId 文档ID
     * @param score 分数
     * @param chars 正文字数
     * @param index 分片序号
     * @return 分片
     */
    private RagChunk chunk(long id, long docId, double score, int chars, int index) {
        return RagChunk.builder().chunkId(id).docId(docId).kbId(KB_ID).score(score)
                .chunkIndex(index).content("年".repeat(chars)).build();
    }

    @Test
    @DisplayName("TC-T1：全局开关关闭 → 跳过裁剪、分片原样透传")
    void globalSwitchOffShouldSkip() {
        properties.setEnabled(false);
        List<RagChunk> chunks = List.of(chunk(1, 10, 0.9, 50, 0), chunk(2, 10, 0.8, 50, 1));
        RagContextTruncateService.TruncateOutcome outcome = service.truncate(chunks, KB_ID);
        assertThat(outcome.status()).isEqualTo(RagContextTruncateService.STATUS_SKIP);
        assertThat(outcome.chunks()).hasSize(2);
        assertThat(outcome.droppedChunks()).isZero();
    }

    @Test
    @DisplayName("TC-T2：知识库单独关闭 → 该库不裁剪")
    void kbSwitchOffShouldSkip() {
        when(store.get(KB_ID)).thenReturn(Optional.of(
                RagTruncateConfig.builder().enabled(false).maxContextTokens(0).strategy("").build()));
        List<RagChunk> chunks = List.of(chunk(1, 10, 0.9, 50, 0));
        RagContextTruncateService.TruncateOutcome outcome = service.truncate(chunks, KB_ID);
        assertThat(outcome.status()).isEqualTo(RagContextTruncateService.STATUS_SKIP);
        assertThat(outcome.chunks()).hasSize(1);
    }

    @Test
    @DisplayName("TC-T3：score 策略 → 按分数累加 token，超限分片丢弃（低分先丢）")
    void scoreStrategyShouldDropLowScoreFirst() {
        // 预算 = 100 - 20 = 80；每片 50 token → 只保留 1 片（最高分）
        List<RagChunk> chunks = List.of(chunk(1, 10, 0.5, 50, 0), chunk(2, 10, 0.9, 50, 1),
                chunk(3, 10, 0.7, 50, 2));
        RagContextTruncateService.TruncateOutcome outcome = service.truncate(chunks, KB_ID);

        assertThat(outcome.status()).isEqualTo(RagContextTruncateService.STATUS_SUCCESS);
        assertThat(outcome.strategy()).isEqualTo(RagTruncateStrategy.SCORE);
        assertThat(outcome.chunks()).hasSize(1);
        assertThat(outcome.chunks().get(0).getChunkId()).as("保留最高分分片").isEqualTo(2L);
        assertThat(outcome.droppedChunks()).isEqualTo(2);
        assertThat(outcome.droppedTokens()).isEqualTo(100);
        assertThat(outcome.keepTokens()).isEqualTo(50);
        assertThat(outcome.budget()).isEqualTo(80);
    }

    @Test
    @DisplayName("TC-T4：recency 策略 → 优先保留文档最新分片，同文档内按位置排序")
    void recencyStrategyShouldPreferLatestDoc() {
        when(store.get(KB_ID)).thenReturn(Optional.of(
                RagTruncateConfig.builder().enabled(true).maxContextTokens(0).strategy(RagTruncateStrategy.RECENCY).build()));
        when(mapper.docUpdatedAt(any())).thenReturn(List.of(
                Map.of("docId", 10L, "updatedAt", "20260101000000"),
                Map.of("docId", 20L, "updatedAt", "20260601000000")));
        List<RagChunk> chunks = List.of(chunk(1, 10, 0.99, 50, 0), chunk(2, 20, 0.10, 50, 1));

        RagContextTruncateService.TruncateOutcome outcome = service.truncate(chunks, KB_ID);

        assertThat(outcome.strategy()).isEqualTo(RagTruncateStrategy.RECENCY);
        assertThat(outcome.chunks()).hasSize(1);
        assertThat(outcome.chunks().get(0).getDocId()).as("保留更新文档的分片（尽管分数更低）").isEqualTo(20L);
    }

    @Test
    @DisplayName("TC-T5：裁剪过程异常（文档时效查询失败）→ 降级透传全部分片并标记 fail")
    void shouldDegradeOnFailure() {
        when(store.get(KB_ID)).thenReturn(Optional.of(
                RagTruncateConfig.builder().enabled(true).maxContextTokens(0)
                        .strategy(RagTruncateStrategy.RECENCY).build()));
        when(mapper.docUpdatedAt(any())).thenThrow(new IllegalStateException("db unavailable"));
        List<RagChunk> chunks = List.of(chunk(1, 10, 0.9, 50, 0), chunk(2, 20, 0.8, 50, 1));

        RagContextTruncateService.TruncateOutcome outcome = service.truncate(chunks, KB_ID);

        assertThat(outcome.status()).isEqualTo(RagContextTruncateService.STATUS_FAIL);
        assertThat(outcome.chunks()).as("降级后全部分片透传").hasSize(2);
        assertThat(outcome.reason()).contains("db unavailable");
    }

    @Test
    @DisplayName("TC-T6：裁剪配置指纹随知识库配置变化（缓存 key 联动失效）")
    void fingerprintShouldChangeWithKbConfig() {
        String before = service.configFingerprint(List.of(KB_ID));
        when(store.get(KB_ID)).thenReturn(Optional.of(
                RagTruncateConfig.builder().enabled(true).maxContextTokens(500)
                        .strategy(RagTruncateStrategy.RECENCY).build()));
        String after = service.configFingerprint(List.of(KB_ID));
        assertThat(after).isNotEqualTo(before).hasSize(16);
    }
}
