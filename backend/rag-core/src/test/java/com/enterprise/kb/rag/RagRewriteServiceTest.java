package com.enterprise.kb.rag;

import com.enterprise.kb.rag.rewrite.RagRewriteClient;
import com.enterprise.kb.rag.rewrite.RagRewriteConfig;
import com.enterprise.kb.rag.rewrite.RagRewriteConfigStore;
import com.enterprise.kb.rag.rewrite.RagRewriteProperties;
import com.enterprise.kb.rag.rewrite.RagRewriteResponse;
import com.enterprise.kb.rag.rewrite.RagRewriteStrategy;
import com.enterprise.kb.rag.service.RagRewriteService;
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
 * 【P3-04】查询改写服务单元测试：双开关、策略生成、异常降级、配置指纹。
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-04：RAG 查询改写服务")
@org.junit.jupiter.api.Tag("unit")
class RagRewriteServiceTest {

    private static final long KB_ID = 9801L;

    private RagRewriteProperties properties;
    private RagRewriteConfigStore store;
    private RagRewriteClient client;
    private RagRewriteService service;

    @BeforeEach
    void setUp() {
        properties = new RagRewriteProperties();
        properties.setEnabled(true);
        properties.setEndpoint("http://127.0.0.1:9998/rewrite");
        properties.setStrategy(RagRewriteStrategy.SIMPLE);
        properties.setMaxSubQueries(3);
        store = mock(RagRewriteConfigStore.class);
        client = mock(RagRewriteClient.class);
        service = new RagRewriteService(properties, store, client);
        when(store.get(any())).thenReturn(Optional.empty());
    }

    /**
     * 构造响应。
     *
     * @param queries 查询列表
     * @return 响应
     */
    private RagRewriteResponse response(String... queries) {
        RagRewriteResponse res = new RagRewriteResponse();
        res.setQueries(List.of(queries));
        return res;
    }

    @Test
    @DisplayName("TC-W1：全局开关关闭 → 跳过改写、使用原始 query，且不调用远端")
    void globalSwitchOffShouldSkip() {
        properties.setEnabled(false);
        RagRewriteService.RewriteOutcome outcome = service.rewrite("年假有几天", KB_ID);
        assertThat(outcome.status()).isEqualTo(RagRewriteService.STATUS_SKIP);
        assertThat(outcome.queries()).containsExactly("年假有几天");
        assertThat(service.enabledFor(KB_ID)).isFalse();
        verify(client, never()).rewrite(anyString(), anyString(), anyInt());
    }

    @Test
    @DisplayName("TC-W2：知识库单独关闭 → 该库不改写（全局仍开启）")
    void kbSwitchOffShouldSkip() {
        when(store.get(KB_ID)).thenReturn(Optional.of(
                RagRewriteConfig.builder().enabled(false).strategy(RagRewriteStrategy.MULTI).maxSubQueries(3).build()));
        RagRewriteService.RewriteOutcome outcome = service.rewrite("年假有几天", KB_ID);
        assertThat(outcome.status()).isEqualTo(RagRewriteService.STATUS_SKIP);
        assertThat(outcome.queries()).containsExactly("年假有几天");
        verify(client, never()).rewrite(anyString(), anyString(), anyInt());
    }

    @Test
    @DisplayName("TC-W3：开启 multi 策略 → 调用远端并生成多条子查询（受 maxSubQueries 限制）")
    void multiStrategyShouldGenerateSubQueries() {
        when(store.get(KB_ID)).thenReturn(Optional.of(
                RagRewriteConfig.builder().enabled(true).strategy(RagRewriteStrategy.MULTI).maxSubQueries(2).build()));
        when(client.rewrite(anyString(), anyString(), anyInt()))
                .thenReturn(response("年假有几天", "年假申请流程", "年假天数规定", "年假制度"));

        RagRewriteService.RewriteOutcome outcome = service.rewrite("年假有几天", KB_ID);

        assertThat(outcome.status()).isEqualTo(RagRewriteService.STATUS_SUCCESS);
        assertThat(outcome.strategy()).isEqualTo(RagRewriteStrategy.MULTI);
        assertThat(outcome.queries()).hasSize(2);
        verify(client).rewrite(anyString(), org.mockito.ArgumentMatchers.eq(RagRewriteStrategy.MULTI), anyInt());
    }

    @Test
    @DisplayName("TC-W3b：simple 策略只保留 1 条且优先取与原始不同的改写")
    void simpleStrategyShouldKeepOne() {
        when(client.rewrite(anyString(), anyString(), anyInt())).thenReturn(response("年假有几天", "年假天数制度"));
        RagRewriteService.RewriteOutcome outcome = service.rewrite("年假有几天", KB_ID);
        assertThat(outcome.queries()).containsExactly("年假天数制度");
    }

    @Test
    @DisplayName("TC-W4：远端异常 → 降级为原始 query 并标记 fail（链路不中断）")
    void shouldDegradeOnFailure() {
        when(client.rewrite(anyString(), anyString(), anyInt())).thenThrow(new RuntimeException("read timed out"));
        RagRewriteService.RewriteOutcome outcome = service.rewrite("年假有几天", KB_ID);
        assertThat(outcome.status()).isEqualTo(RagRewriteService.STATUS_FAIL);
        assertThat(outcome.queries()).as("降级后使用原始 query").containsExactly("年假有几天");
        assertThat(outcome.reason()).contains("read timed out");
    }

    @Test
    @DisplayName("TC-W4b：远端返回空/格式异常 → 同样降级为原始 query")
    void shouldDegradeOnEmptyResponse() {
        when(client.rewrite(anyString(), anyString(), anyInt())).thenReturn(new RagRewriteResponse());
        RagRewriteService.RewriteOutcome outcome = service.rewrite("年假有几天", KB_ID);
        assertThat(outcome.status()).isEqualTo(RagRewriteService.STATUS_FAIL);
        assertThat(outcome.queries()).containsExactly("年假有几天");
    }

    @Test
    @DisplayName("TC-W5：改写策略指纹随知识库配置变化（缓存 key 联动失效）")
    void fingerprintShouldChangeWithKbConfig() {
        String before = service.configFingerprint(List.of(KB_ID));
        when(store.get(KB_ID)).thenReturn(Optional.of(
                RagRewriteConfig.builder().enabled(true).strategy(RagRewriteStrategy.DECOMPOSE).maxSubQueries(5).build()));
        String after = service.configFingerprint(List.of(KB_ID));
        assertThat(after).isNotEqualTo(before).hasSize(16);
    }
}
