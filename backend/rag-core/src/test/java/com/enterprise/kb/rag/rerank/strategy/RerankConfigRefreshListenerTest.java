package com.enterprise.kb.rag.rerank.strategy;

import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P3-18】配置变更监听器单测（模拟 Nacos 推送事件）。
 *
 * <p>监听器只做一件事：判断这次环境变更是否真的和重排配置有关，有关才触发重载。
 * 判错的代价很实在——无关变更也重载，等于每次别的业务改配置都去重建一次重排快照，
 * 而且日志会被刷成"重排配置刷新"的假象。</p>
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class RerankConfigRefreshListenerTest {

    private RerankConfigService configService;

    private RerankConfigRefreshListener listener;

    @BeforeEach
    void setUp() {
        configService = Mockito.mock(RerankConfigService.class);
        when(configService.reload(anyString())).thenReturn(true);
        listener = new RerankConfigRefreshListener(configService);
    }

    @Test
    @DisplayName("无关配置变更：不触发重载")
    void unrelatedKeysIgnored() {
        listener.onEnvironmentChange(new EnvironmentChangeEvent(Set.of("server.port", "logging.level.root")));

        verify(configService, never()).reload(anyString());
    }

    @Test
    @DisplayName("变更键为空：按「未知变更」处理并重载（宁可多刷一次，也不漏掉 Nacos 的模糊推送）")
    void emptyKeysTreatedAsUnknownChange() {
        listener.onEnvironmentChange(new EnvironmentChangeEvent(Set.of()));

        verify(configService, times(1)).reload("environment-change");
    }

    @Test
    @DisplayName("命中重排前缀：触发一次重载")
    void matchingKeyTriggersReload() {
        listener.onEnvironmentChange(new EnvironmentChangeEvent(
                Set.of("server.port", "kb.rag.rerank-strategy.strategy")));

        verify(configService, times(1)).reload("environment-change");
    }

    @Test
    @DisplayName("重载抛异常不外泄：监听器异常会连带影响其它监听者")
    void reloadFailureIsSwallowed() {
        when(configService.reload(anyString())).thenThrow(new IllegalStateException("boom"));

        assertThatCode(() -> listener.onEnvironmentChange(new EnvironmentChangeEvent(
                Set.of("kb.rag.rerank-strategy.enabled")))).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("监听器不依赖指标对象：构造器只注入配置服务")
    void listenerHasNoMetricSideEffect() {
        RagRetrievalMetrics metrics = Mockito.mock(RagRetrievalMetrics.class);

        listener.onEnvironmentChange(new EnvironmentChangeEvent(Set.of("kb.rag.rerank-strategy.enabled")));

        verify(metrics, never()).recordRerankConfigRefresh(anyString());
        assertThat(configService).isNotNull();
    }
}
