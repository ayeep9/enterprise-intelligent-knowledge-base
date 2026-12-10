package com.enterprise.kb.rag.redis;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-24】请求级批量上下文：预取登记、穿透判定、跳过标记、嵌套深度与清理。
 *
 * <p>该上下文是 ThreadLocal 的，任何用例结束后都必须 {@link RagRedisBatchContext#close()}，
 * 否则线程复用会把上下文带给后续用例。</p>
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class RagRedisBatchContextTest {

    @AfterEach
    void tearDown() {
        RagRedisBatchContext.close();
    }

    @Test
    @DisplayName("TC-C1 open 后 current 可见，初始不覆盖任何 key")
    void openExposesCurrent() {
        RagRedisBatchContext context = RagRedisBatchContext.open("trace-c1");

        assertThat(RagRedisBatchContext.current()).isSameAs(context);
        assertThat(context.traceId()).isEqualTo("trace-c1");
        assertThat(context.prefetchedDone()).isFalse();
        assertThat(context.coveredSize()).isZero();
        assertThat(context.covers("kb:rag:rewrite:cfg:1")).isFalse();
        assertThat(context.depth()).isZero();
        assertThat(context.skipped()).isFalse();
    }

    @Test
    @DisplayName("TC-C2 close 后 current 为空（避免线程复用串数据）")
    void closeClearsCurrent() {
        RagRedisBatchContext.open("trace-c2");

        RagRedisBatchContext.close();

        assertThat(RagRedisBatchContext.current()).isNull();
    }

    @Test
    @DisplayName("TC-C3 预取登记后命中 key 返回本地值，未命中 key 仍回源")
    void recordPrefetchMakesKeysCovered() {
        RagRedisBatchContext context = RagRedisBatchContext.open("trace-c3");
        Map<String, String> values = new LinkedHashMap<>();
        values.put("kb:rag:rewrite:cfg:1", "{\"enabled\":true}");
        values.put("kb:rag:slow:cfg:1", null);

        context.recordPrefetch(values, 7L);

        assertThat(context.prefetchedDone()).isTrue();
        assertThat(context.prefetchCostMs()).isEqualTo(7L);
        assertThat(context.coveredSize()).isEqualTo(2);
        assertThat(context.covers("kb:rag:rewrite:cfg:1")).isTrue();
        assertThat(context.value("kb:rag:rewrite:cfg:1")).isEqualTo("{\"enabled\":true}");
        assertThat(context.covers("kb:rag:slow:cfg:1")).isTrue();
        assertThat(context.value("kb:rag:slow:cfg:1")).isNull();
        assertThat(context.covers("kb:rag:rerank:cfg:1")).isFalse();
    }

    @Test
    @DisplayName("TC-C4 预取失败时所有尝试 key 视为不存在，请求内不再回源（避免放大故障）")
    void recordPrefetchFailureCoversKeysWithNull() {
        RagRedisBatchContext context = RagRedisBatchContext.open("trace-c4");

        context.recordPrefetchFailure(List.of("kb:rag:circuit:cfg:2", "kb:rag:parallel:cfg:2"), 12L);

        assertThat(context.prefetchedDone()).isTrue();
        assertThat(context.prefetchCostMs()).isEqualTo(12L);
        assertThat(context.covers("kb:rag:circuit:cfg:2")).isTrue();
        assertThat(context.value("kb:rag:circuit:cfg:2")).isNull();
        assertThat(context.coveredSize()).isEqualTo(2);
    }

    @Test
    @DisplayName("TC-C5 skip 标记可开关，供缓存熔断链路临时绕过批量")
    void skipFlagIsToggleable() {
        RagRedisBatchContext context = RagRedisBatchContext.open("trace-c5");

        context.skip(true);
        assertThat(context.skipped()).isTrue();

        context.skip(false);
        assertThat(context.skipped()).isFalse();
    }

    @Test
    @DisplayName("TC-C6 嵌套深度可记录并逐层还原")
    void depthIsTracked() {
        RagRedisBatchContext context = RagRedisBatchContext.open("trace-c6");

        context.enter();
        assertThat(context.depth()).isEqualTo(1);

        context.enter();
        assertThat(context.depth()).isEqualTo(2);

        context.exit();
        assertThat(context.depth()).isEqualTo(1);

        context.exit();
        assertThat(context.depth()).isZero();
    }

    @Test
    @DisplayName("TC-C7 重复 open 复用同一实例（过滤器重入安全），close 后再开才是新上下文")
    void reopenReusesExistingContextUntilClosed() {
        RagRedisBatchContext first = RagRedisBatchContext.open("trace-old");
        RagRedisBatchContext second = RagRedisBatchContext.open("trace-new");

        assertThat(second).isSameAs(first);
        assertThat(second.traceId()).isEqualTo("trace-old");

        RagRedisBatchContext.close();
        RagRedisBatchContext fresh = RagRedisBatchContext.open("trace-new");

        assertThat(fresh).isNotSameAs(first);
        assertThat(fresh.traceId()).isEqualTo("trace-new");
    }

    @Test
    @DisplayName("TC-C8 上下文按线程隔离，主线程开启不影响子线程")
    void contextIsThreadLocal() throws Exception {
        RagRedisBatchContext.open("trace-main");

        final RagRedisBatchContext[] other = new RagRedisBatchContext[1];
        Thread thread = new Thread(() -> other[0] = RagRedisBatchContext.current());
        thread.start();
        thread.join();

        assertThat(other[0]).isNull();
        assertThat(RagRedisBatchContext.current().traceId()).isEqualTo("trace-main");
    }
}
