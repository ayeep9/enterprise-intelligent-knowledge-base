package com.enterprise.kb.common.trace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.enterprise.kb.common.error.BizException;
import com.enterprise.kb.common.error.ErrorCode;
import com.enterprise.kb.common.exception.GlobalExceptionHandler;
import com.enterprise.kb.common.web.TraceIdFilter;
import com.enterprise.kb.rag.caching.layer.RagLayeredCacheService;
import com.enterprise.kb.rag.caching.layer.pubsub.CacheInvalidateMessage;
import com.enterprise.kb.rag.caching.layer.pubsub.RagCacheInvalidateSubService;
import com.enterprise.kb.rag.caching.layer.pubsub.RagCachePubSubCodec;
import com.enterprise.kb.rag.caching.layer.pubsub.RagCachePubSubConfigService;
import com.enterprise.kb.rag.caching.layer.pubsub.RagCachePubSubInstance;
import com.enterprise.kb.rag.caching.layer.pubsub.RagCachePubSubValidator;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validation;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * 【E-02】traceId 全链路贯通单测：过滤器 / 裸线程池 / 线程复用 / 订阅 / 调度 / 异常路径 / 旧消息兼容。
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("E-02 MDC traceId 全链路贯通")
@org.junit.jupiter.api.Tag("unit")
class TraceContextTest {

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    @DisplayName("TC-TR01 无上游头：过滤器生成 traceId，响应头与 MDC 一致，结束后清理")
    void filterGeneratesTraceId() throws Exception {
        TraceIdFilter filter = new TraceIdFilter();
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/rag/query");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> insideMdc = new AtomicReference<>();

        filter.doFilter(request, response, (req, res) -> insideMdc.set(TraceContext.currentOrNull()));

        String header = response.getHeader(TraceIdFilter.TRACE_ID_HEADER);
        assertThat(header).isNotBlank().hasSize(32).doesNotContain("-");
        assertThat(insideMdc.get()).isEqualTo(header);
        assertThat(MDC.get(TraceContext.TRACE_ID)).isNull();
    }

    @Test
    @DisplayName("TC-TR02 带 X-Trace-Id：沿用上游值，不覆盖")
    void filterReusesUpstreamTraceId() throws Exception {
        TraceIdFilter filter = new TraceIdFilter();
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/rag/query");
        request.addHeader(TraceIdFilter.TRACE_ID_HEADER, "upstream-trace-001");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> insideMdc = new AtomicReference<>();

        filter.doFilter(request, response, (req, res) -> insideMdc.set(TraceContext.currentOrNull()));

        assertThat(response.getHeader(TraceIdFilter.TRACE_ID_HEADER)).isEqualTo("upstream-trace-001");
        assertThat(insideMdc.get()).isEqualTo("upstream-trace-001");
    }

    @Test
    @DisplayName("TC-TR03 裸线程池任务内读到同一 traceId")
    void threadPoolTaskSeesSameTraceId() throws Exception {
        TraceContext.bind("pool-trace-001");
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            AtomicReference<String> inside = new AtomicReference<>();
            CountDownLatch latch = new CountDownLatch(1);
            pool.submit(TraceContext.wrap(() -> {
                inside.set(TraceContext.currentOrNull());
                latch.countDown();
            }));
            assertThat(latch.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(inside.get()).isEqualTo("pool-trace-001");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("TC-TR04 线程复用：第二个任务不残留第一个任务的 traceId")
    void threadReuseDoesNotLeak() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            TraceContext.bind("trace-first");
            AtomicReference<String> first = new AtomicReference<>();
            AtomicReference<String> second = new AtomicReference<>();
            CountDownLatch latch = new CountDownLatch(2);
            pool.submit(TraceContext.wrap(() -> {
                first.set(TraceContext.currentOrNull());
                latch.countDown();
            }));
            TraceContext.clear();

            pool.submit(TraceContext.wrap(() -> {
                second.set(MDC.get(TraceContext.TRACE_ID));
                latch.countDown();
            }));
            assertThat(latch.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(first.get()).isEqualTo("trace-first");
            assertThat(second.get()).isNull();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("TC-TR05 订阅消息带 traceId：handleMessage 内 MDC 与消息一致；无 traceId 时生成 pubsub- 且不报错")
    void subscriberBindsMessageTraceId() {
        RagLayeredCacheService layered = mock(RagLayeredCacheService.class);
        when(layered.invalidateLocalByKeys(anyCollection())).thenReturn(1);
        RagCacheInvalidateSubService service = subService(layered);
        RagCachePubSubCodec codec = new RagCachePubSubCodec(new ObjectMapper());

        AtomicReference<String> seen = new AtomicReference<>();
        when(layered.invalidateLocalByKeys(anyCollection())).thenAnswer(inv -> {
            seen.set(TraceContext.currentOrNull());
            return 1;
        });

        String json = codec.encode(new CacheInvalidateMessage("m-1",
                CacheInvalidateMessage.InvalidateType.KEY, List.of("k1"), "inst-other", 1L, "trace-from-publisher"));
        assertThat(service.handleRaw(json)).isTrue();
        assertThat(seen.get()).isEqualTo("trace-from-publisher");

        // 旧消息（无 traceId 字段）→ 生成 pubsub- 前缀，且不抛
        String legacy = "{\"msgId\":\"m-2\",\"type\":\"KEY\",\"targets\":[\"k2\"],\"senderInstanceId\":\"inst-other\",\"timestamp\":1}";
        AtomicReference<String> legacySeen = new AtomicReference<>();
        when(layered.invalidateLocalByKeys(anyCollection())).thenAnswer(inv -> {
            legacySeen.set(TraceContext.currentOrNull());
            return 1;
        });
        assertThat(service.handleRaw(legacy)).isTrue();
        assertThat(legacySeen.get()).startsWith(TraceContext.PREFIX_PUBSUB);
    }

    @Test
    @DisplayName("TC-TR06 定时任务：进入任务有 sched- 前缀，结束后 MDC 清空")
    void scheduledTaskUsesSchedPrefix() throws Exception {
        ThreadPoolTaskScheduler delegate = new ThreadPoolTaskScheduler();
        delegate.setPoolSize(1);
        delegate.setThreadNamePrefix("e02-sched-");
        delegate.initialize();
        TraceTaskScheduler scheduler = new TraceTaskScheduler(delegate);
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<String> inside = new AtomicReference<>();
        AtomicReference<Boolean> clearedAfter = new AtomicReference<>();
        try {
            ScheduledFuture<?> future = scheduler.schedule(TraceContext.wrapScheduled(() -> {
                inside.set(TraceContext.currentOrNull());
                latch.countDown();
            }), Instant.now());
            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
            future.get(5, TimeUnit.SECONDS);
            clearedAfter.set(MDC.get(TraceContext.TRACE_ID) == null);
            assertThat(inside.get()).startsWith(TraceContext.PREFIX_SCHED);
            assertThat(clearedAfter.get()).isTrue();
        } finally {
            ((ThreadPoolTaskScheduler) scheduler.unwrap()).shutdown();
        }
    }

    @Test
    @DisplayName("TC-TR07 异常路径：响应体 traceId 与 MDC traceId 一致")
    void errorResponseTraceIdMatchesMdc() {
        TraceContext.bind("err-trace-007");
        GlobalExceptionHandler handler = new GlobalExceptionHandler();
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/rag/query");

        com.enterprise.kb.common.api.Result<Void> body = handler.handleBizException(
                new BizException(ErrorCode.PARAM_ERROR, "topK 过小"), request);

        assertThat(body.getTraceId()).isEqualTo("err-trace-007");
        assertThat(MDC.get(TraceContext.TRACE_ID)).isEqualTo("err-trace-007");
    }

    @Test
    @DisplayName("TC-TR08 旧版消息（DTO 无 traceId 字段）反序列化不抛错，traceId 为 null")
    void legacyMessageDeserializesWithoutTraceId() {
        RagCachePubSubCodec codec = new RagCachePubSubCodec(new ObjectMapper());
        String legacy = "{\"msgId\":\"m-old\",\"type\":\"ALL_LOCAL\",\"targets\":[],\"senderInstanceId\":\"inst-x\",\"timestamp\":5}";

        CacheInvalidateMessage decoded = codec.decode(legacy);

        assertThat(decoded.msgId()).isEqualTo("m-old");
        assertThat(decoded.traceId()).isNull();
        assertThat(new CacheInvalidateMessage("m", CacheInvalidateMessage.InvalidateType.ALL_LOCAL,
                List.of(), "inst", 1L)).satisfies(m -> assertThat(m.traceId()).isNull());
    }

    @Test
    @DisplayName("TC-TR09 前缀生成规则与占位符口径")
    void prefixAndPlaceholderRules() {
        assertThat(TraceContext.newTraceId(null)).hasSize(32).doesNotContain("-");
        String sched = TraceContext.newTraceId(TraceContext.PREFIX_SCHED);
        assertThat(sched).startsWith("sched-").hasSizeLessThanOrEqualTo(32);
        String pubsub = TraceContext.newTraceId(TraceContext.PREFIX_PUBSUB);
        assertThat(pubsub).startsWith("pubsub-").hasSizeLessThanOrEqualTo(32);
        assertThat(TraceContext.current()).isEqualTo(TraceContext.EMPTY_TRACE_ID);
        TraceContext.bind(" ");
        assertThat(TraceContext.current()).isEqualTo(TraceContext.EMPTY_TRACE_ID);
    }

    @Test
    @DisplayName("TC-TR10 Callable 包装保留返回值与 traceId")
    void callableWrapperKeepsResult() throws Exception {
        TraceContext.bind("call-trace");
        Callable<String> callable = TraceContext.wrap(() -> TraceContext.currentOrNull());
        assertThat(callable.call()).isEqualTo("call-trace");
        assertThat(MDC.get(TraceContext.TRACE_ID)).isNull();
    }

    private RagCacheInvalidateSubService subService(RagLayeredCacheService layered) {
        MockEnvironment environment = new MockEnvironment();
        environment.setProperty("kb.rag.cache-pubsub.enable", "true");
        environment.setProperty("kb.rag.cache-pubsub.local-ignore-self", "true");
        RagCachePubSubConfigService configService = new RagCachePubSubConfigService(environment,
                new RagCachePubSubValidator(Validation.buildDefaultValidatorFactory().getValidator()));
        return new RagCacheInvalidateSubService(configService, new RagCachePubSubCodec(new ObjectMapper()),
                new RagCachePubSubInstance("kb-backend-test"), layered, mock(StringRedisTemplate.class));
    }
}
