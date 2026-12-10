package com.enterprise.kb.rag.caching.layer;

import com.enterprise.kb.common.cache.RetrievalCacheGate;
import com.enterprise.kb.common.metrics.MetricsProperties;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.rag.caching.RagCacheProperties;

import com.enterprise.kb.rag.caching.CachedRetrieval;
import com.enterprise.kb.rag.dto.RagChunk;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.service.RagCacheService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;

/**
 * 【P3-20】分层缓存读写单元测试。
 *
 * <p>覆盖：本地一级命中、Redis 二级命中并回填、两级穿透、开关委托、
 * 排除规则（库 / 分数）、key 维度隔离（topK / 路由模式）、失效、
 * 内容指纹变化自动失效、并发读写。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-20 分层缓存：分层命中、排除规则与失效")
@org.junit.jupiter.api.Tag("unit")
class RagLayeredCacheServiceTest {

    private static final String PREFIX = "kb:rag:cache:layer";

    private static final Long USER = 1L;

    private static final List<Long> SCOPE = List.of(1001L, 1002L);

    private RagCacheService legacy;

    private RagCacheConfigService configService;

    private StringRedisTemplate redis;

    private ValueOperations<String, String> valueOps;

    private ZSetOperations<String, String> zsetOps;

    private SetOperations<String, String> setOps;

    private SimpleMeterRegistry registry;

    private RagLayeredCacheService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        legacy = Mockito.mock(RagCacheService.class);
        configService = Mockito.mock(RagCacheConfigService.class);
        redis = Mockito.mock(StringRedisTemplate.class);
        valueOps = Mockito.mock(ValueOperations.class);
        zsetOps = Mockito.mock(ZSetOperations.class);
        setOps = Mockito.mock(SetOperations.class);
        registry = new SimpleMeterRegistry();

        lenient().when(legacy.enabled()).thenReturn(true);
        lenient().when(legacy.cacheable(anyString())).thenReturn(true);
        lenient().when(legacy.contentVersion(any())).thenReturn("ver-1");
        lenient().when(configService.getCurrentConfig()).thenReturn(config(true, true));
        lenient().when(redis.opsForValue()).thenReturn(valueOps);
        lenient().when(redis.opsForZSet()).thenReturn(zsetOps);
        lenient().when(redis.opsForSet()).thenReturn(setOps);

        RagCacheProperties legacyProps = new RagCacheProperties();
        legacyProps.setKeyPrefix(PREFIX);
        service = new RagLayeredCacheService(legacy, configService, redis, new ObjectMapper(), legacyProps);
        ReflectionTestUtils.setField(service, "metrics", new RagRetrievalMetrics(registry));
        RetrievalCacheGate.reset();
        new MetricsRegistry(registry, new MetricsProperties(), null);
    }

    @AfterEach
    void tearDownGate() {
        // 静态总闸跨用例共享，必须复位，否则后序用例会被本类的开关影响到
        RetrievalCacheGate.reset();
    }

    @DisplayName("【P6-09 D24】全局总闸关闭：分层缓存读写预热判重全部短路并打 off_skip")
    @Test
    void globalGateOffShortCircuitsLayeredCache() {
        RetrievalCacheGate.setEnabled(false);
        CacheKeyContext context = context(5);

        service.put(USER, SCOPE, "annual leave", "extra", context, value(), 0L);
        Optional<CachedRetrieval> hit = service.get(USER, SCOPE, "annual leave", "extra", context);
        boolean warmed = service.warmLocal(USER, SCOPE, "annual leave", "extra", context, value(), 0L);
        boolean contains = service.containsLocal(USER, SCOPE, "annual leave", "extra", context);

        assertThat(hit).isEmpty();
        assertThat(warmed).isFalse();
        assertThat(contains).isFalse();
        assertThat(service.localSize()).isZero();
        // 不读、不写、不预热：Redis 一次都不该碰
        verify(redis, never()).opsForValue();
        verify(redis, never()).opsForZSet();
        double offSkip = registry.get("app.rag.retrieval.cache_switch_total")
                .tag("action", "off_skip").counter().count();
        assertThat(offSkip).isEqualTo(4.0D);
    }

    @DisplayName("【P6-10 D27】总闸关闭时 CACHE_GLOBAL_OFF 以 INFO 级别可见")
    @Test
    void globalGateOffLogsAtInfoLevel() {
        Logger logger = (Logger) LoggerFactory.getLogger(RagLayeredCacheService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            RetrievalCacheGate.setEnabled(false);
            service.containsLocal(USER, SCOPE, "annual leave", "extra", context(5));
            assertThat(appender.list).anySatisfy(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.INFO);
                assertThat(event.getFormattedMessage()).contains("CACHE_GLOBAL_OFF");
            });
        } finally {
            logger.detachAppender(appender);
            appender.stop();
            RetrievalCacheGate.reset();
        }
    }

    @DisplayName("【P6-09 D24】全局总闸开启：分层缓存原有读写逻辑不受影响")
    @Test
    void globalGateOnKeepsLayeredBehavior() {
        RetrievalCacheGate.setEnabled(true);
        CacheKeyContext context = context(5);
        service.put(USER, SCOPE, "annual leave", "extra", context, value(), 0L);

        Optional<CachedRetrieval> hit = service.get(USER, SCOPE, "annual leave", "extra", context);

        assertThat(hit).isPresent();
        assertThat(hit.get().getContexts()).hasSize(1);
        assertThat(service.localSize()).isEqualTo(1);
        assertThat(registry.find("app.rag.retrieval.cache_switch_total")
                .tag("action", "off_skip").counter()).isNull();
    }

    @DisplayName("一级命中：写入后本地直接返回，不再读 Redis")
    @Test
    void localHitReturnsWithoutReadingRedis() {
        CacheKeyContext context = context(5);
        service.put(USER, SCOPE, "annual leave", "extra", context, value(), 0L);

        Optional<CachedRetrieval> hit = service.get(USER, SCOPE, "annual leave", "extra", context);

        assertThat(hit).isPresent();
        assertThat(hit.get().getContexts()).hasSize(1);
        verify(redis, times(1)).opsForValue();
        assertThat(counter(RagMetricsConstant.LAYER_LOCAL, RagMetricsConstant.HIT_TYPE_LOCAL)).isEqualTo(1.0D);
    }

    @DisplayName("二级命中：本地为空时读 Redis 并回填本地，第二次直接命中本地")
    @Test
    void redisHitBackfillsLocal() {
        CacheKeyContext context = context(5);
        CachedRetrieval cached = value();
        String json;
        try {
            json = new ObjectMapper().writeValueAsString(cached);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
        when(valueOps.get(anyString())).thenReturn(json);

        Optional<CachedRetrieval> first = service.get(USER, SCOPE, "annual leave", "extra", context);
        Optional<CachedRetrieval> second = service.get(USER, SCOPE, "annual leave", "extra", context);

        assertThat(first).isPresent();
        assertThat(second).isPresent();
        verify(redis, times(1)).opsForValue();
        assertThat(counter(RagMetricsConstant.LAYER_REDIS, RagMetricsConstant.HIT_TYPE_REDIS)).isEqualTo(1.0D);
        assertThat(counter(RagMetricsConstant.LAYER_LOCAL, RagMetricsConstant.HIT_TYPE_LOCAL)).isEqualTo(1.0D);
    }

    @DisplayName("两级穿透：都未命中返回空并记 miss")
    @Test
    void bothLayersMiss() {
        when(valueOps.get(anyString())).thenReturn(null);

        Optional<CachedRetrieval> hit = service.get(USER, SCOPE, "annual leave", "extra", context(5));

        assertThat(hit).isEmpty();
        assertThat(counter(RagMetricsConstant.LAYER_LOCAL, RagMetricsConstant.HIT_TYPE_MISS)).isEqualTo(1.0D);
    }

    @DisplayName("分层关闭：原样委托旧实现，key 口径不变")
    @Test
    void disabledDelegatesToLegacy() {
        when(configService.getCurrentConfig()).thenReturn(config(false, true));
        when(legacy.get(eq(USER), eq(SCOPE), eq("annual leave"), eq("legacy-hash")))
                .thenReturn(Optional.of(value()));

        Optional<CachedRetrieval> hit = service.get(USER, SCOPE, "annual leave", "legacy-hash", context(5));

        assertThat(hit).isPresent();
        verify(legacy).get(USER, SCOPE, "annual leave", "legacy-hash");
        verify(redis, never()).opsForValue();
    }

    @DisplayName("排除规则：范围内含排除库时不写缓存")
    @Test
    void excludedKbSkipsWrite() {
        when(configService.getCurrentConfig()).thenReturn(configWithExclude(List.of(1002L), 0.0D));

        service.put(USER, SCOPE, "annual leave", "extra", context(5), value(), 0L);

        verify(valueOps, never()).set(anyString(), anyString(), any(Duration.class));
        assertThat(service.localSize()).isZero();
    }

    @DisplayName("排除规则：首条分数低于阈值时不写缓存")
    @Test
    void lowScoreSkipsWrite() {
        when(configService.getCurrentConfig()).thenReturn(configWithExclude(List.of(), 0.9D));

        service.put(USER, SCOPE, "annual leave", "extra", context(5), value(), 0L);

        verify(valueOps, never()).set(anyString(), anyString(), any(Duration.class));
    }

    @DisplayName("key 维度：topK 不同则缓存 key 不同")
    @Test
    void topKIsPartOfKey() {
        service.put(USER, SCOPE, "annual leave", "extra", context(5), value(), 0L);
        service.put(USER, SCOPE, "annual leave", "extra", context(10), value(), 0L);

        String key5 = service.layeredKey(config(true, true), USER, SCOPE, "annual leave", "legacy-hash", context(5));
        String key10 = service.layeredKey(config(true, true), USER, SCOPE, "annual leave", "legacy-hash", context(10));
        assertThat(key5).isNotEqualTo(key10);
        verify(valueOps, times(2)).set(anyString(), anyString(), any(Duration.class));
    }

    @DisplayName("key 维度：路由模式不同则缓存 key 不同（串行/并行不串缓存）")
    @Test
    void routeModeIsPartOfKey() {
        CacheKeyContext parallel = new CacheKeyContext(5, 0.3D, "rerank-fp", "parallel");
        CacheKeyContext priority = new CacheKeyContext(5, 0.3D, "rerank-fp", "priority_sequence");

        String keyParallel = service.layeredKey(config(true, true), USER, SCOPE, "annual leave", "legacy-hash", parallel);
        String keyPriority = service.layeredKey(config(true, true), USER, SCOPE, "annual leave", "legacy-hash", priority);

        assertThat(keyParallel).isNotEqualTo(keyPriority);
        assertThat(keyParallel).startsWith(PREFIX);
    }

    @DisplayName("失效：按知识库删除 L2 索引集合并清空本地")
    @Test
    void invalidateByKbClearsIndexSet() {
        when(setOps.members(PREFIX + ":kb:1001")).thenReturn(Set.of(PREFIX + ":1:a:b"));
        when(redis.delete(anyString())).thenReturn(true);

        long removed = service.invalidateByKb(1001L);

        assertThat(removed).isEqualTo(1L);
        verify(redis).delete(PREFIX + ":1:a:b");
        verify(redis).delete(PREFIX + ":kb:1001");
    }

    @DisplayName("失效：按 query 删除匹配后缀的 key")
    @Test
    void invalidateByQueryDeletesMatchingKeys() {
        String suffix = com.enterprise.kb.rag.caching.RagCacheKey
                .sha256(com.enterprise.kb.rag.caching.RagCacheKey.normalize("annual leave"))
                .substring(0, 32);
        when(zsetOps.range(PREFIX + ":index", 0, -1))
                .thenReturn(Set.of(PREFIX + ":1:a:" + suffix, PREFIX + ":2:b:" + suffix));
        when(redis.delete(anyString())).thenReturn(true);

        long removed = service.invalidateByQuery("Annual Leave");

        assertThat(removed).isEqualTo(2L);
        verify(redis).delete(PREFIX + ":1:a:" + suffix);
        verify(redis).delete(PREFIX + ":2:b:" + suffix);
    }

    @DisplayName("内容指纹变化：Redis 值被判陈旧，自动删除并返回未命中")
    @Test
    void staleContentVersionEvicts() {
        CachedRetrieval stale = CachedRetrieval.builder()
                .searchedKbIds(SCOPE)
                .candidateCount(1)
                .contexts(value().getContexts())
                .filteredCount(0)
                .estimatedTokens(8)
                .vectorMs(12L)
                .rerankMs(3L)
                .cachedAt(System.currentTimeMillis())
                .contentVersion("ver-old")
                .build();
        String json;
        try {
            json = new ObjectMapper().writeValueAsString(stale);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
        when(valueOps.get(anyString())).thenReturn(json);
        when(legacy.contentVersion(any())).thenReturn("ver-new");

        Optional<CachedRetrieval> hit = service.get(USER, SCOPE, "annual leave", "extra", context(5));

        assertThat(hit).isEmpty();
        verify(redis).delete(anyString());
    }

    @DisplayName("并发读写：多线程 put/get 不抛异常且条目可命中")
    @Test
    void concurrentReadWriteIsSafe() throws Exception {
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger errors = new AtomicInteger();
        for (int i = 0; i < threads; i++) {
            final int index = i;
            pool.submit(() -> {
                try {
                    start.await();
                    CacheKeyContext context = context(5);
                    service.put(USER, SCOPE, "annual leave " + index, "extra", context, value(), 0L);
                    service.get(USER, SCOPE, "annual leave " + index, "extra", context);
                } catch (Exception ex) {
                    errors.incrementAndGet();
                }
            });
        }
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();

        assertThat(errors.get()).isZero();
        assertThat(service.localSize()).isEqualTo(threads);
    }

    private CacheKeyContext context(int topK) {
        return new CacheKeyContext(topK, 0.3D, "rerank-fp", "parallel");
    }

    private RagCacheConfig config(boolean enable, boolean local) {
        return new RagCacheConfig(enable, local ? "multi" : "single", 100, 60_000L, 600_000L, PREFIX,
                false, 20, "ttl", 1.0D, 0.0D, List.of(), System.currentTimeMillis());
    }

    private RagCacheConfig configWithExclude(List<Long> excludeKbIds, double excludeScore) {
        return new RagCacheConfig(true, "multi", 100, 60_000L, 600_000L, PREFIX,
                false, 20, "ttl", 1.0D, excludeScore, excludeKbIds, System.currentTimeMillis());
    }

    private CachedRetrieval value() {
        return CachedRetrieval.builder()
                .searchedKbIds(SCOPE)
                .candidateCount(1)
                .contexts(List.of(RagChunk.builder()
                        .chunkId(1L)
                        .chunkIndex(0)
                        .docId(11L)
                        .docName("doc.txt")
                        .kbId(1001L)
                        .kbName("kb")
                        .content("annual leave policy")
                        .charStart(0)
                        .charEnd(19)
                        .vectorScore(0.8F)
                        .keywordScore(1.2D)
                        .score(0.7D)
                        .build()))
                .filteredCount(0)
                .estimatedTokens(8)
                .vectorMs(12L)
                .rerankMs(3L)
                .cachedAt(System.currentTimeMillis())
                .contentVersion("ver-1")
                .build();
    }

    private double counter(String layer, String hitType) {
        io.micrometer.core.instrument.Counter counter = registry
                .find(RagMetricsConstant.METRIC_CACHE_LAYER_TOTAL)
                .tag(RagMetricsConstant.TAG_LAYER, layer)
                .tag(RagMetricsConstant.TAG_HIT_TYPE, hitType)
                .counter();
        return counter == null ? 0.0D : counter.count();
    }
}
