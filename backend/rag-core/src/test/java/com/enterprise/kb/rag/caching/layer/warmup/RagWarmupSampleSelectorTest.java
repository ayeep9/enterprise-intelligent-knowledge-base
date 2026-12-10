package com.enterprise.kb.rag.caching.layer.warmup;

import com.enterprise.kb.rag.mapper.RagCacheWarmupMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P3-32】预热样本选择器单测。
 *
 * <p>覆盖：正常选取、去重、空白与超长过滤、上限截断、mapper 异常降级为空。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-32 预热样本选择")
@org.junit.jupiter.api.Tag("unit")
class RagWarmupSampleSelectorTest {

    private final RagCacheWarmupMapper mapper = mock(RagCacheWarmupMapper.class);
    private final RagWarmupSampleSelector selector = new RagWarmupSampleSelector(mapper);

    @Test
    @DisplayName("TC-WS1 正常选取并按上限截断")
    void selectsAndTruncates() {
        when(mapper.selectHotQueries(eq(2L), any(LocalDateTime.class), eq(3)))
                .thenReturn(List.of("q1", "q2", "q3"));
        List<String> samples = selector.select(2L, 3, null);
        assertThat(samples).containsExactly("q1", "q2", "q3");
    }

    @Test
    @DisplayName("TC-WS2 去重并过滤空白、超长 query")
    void normalizesAndDeduplicates() {
        when(mapper.selectHotQueries(eq(2L), any(LocalDateTime.class), anyInt()))
                .thenReturn(List.of("  q1  ", "q1", "", "   ", "q2", "x".repeat(201)));
        List<String> samples = selector.select(2L, 10, 3);
        assertThat(samples).containsExactly("q1", "q2");
    }

    @Test
    @DisplayName("TC-WS3 mapper 返回空时结果为空")
    void emptyWhenNoHistory() {
        when(mapper.selectHotQueries(eq(9L), any(LocalDateTime.class), anyInt())).thenReturn(List.of());
        assertThat(selector.select(9L, 10, null)).isEmpty();
    }

    @Test
    @DisplayName("TC-WS4 mapper 异常降级为空且不抛")
    void mapperFailureReturnsEmpty() {
        when(mapper.selectHotQueries(eq(3L), any(LocalDateTime.class), anyInt()))
                .thenThrow(new IllegalStateException("db down"));
        assertThat(selector.select(3L, 10, null)).isEmpty();
    }

    @Test
    @DisplayName("TC-WS5 kbId 为空时不查库")
    void nullKbSkipsQuery() {
        assertThat(selector.select(null, 10, null)).isEmpty();
        verify(mapper, never()).selectHotQueries(any(), any(), anyInt());
    }
}
