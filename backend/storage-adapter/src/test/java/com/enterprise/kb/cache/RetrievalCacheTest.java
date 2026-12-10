package com.enterprise.kb.cache;

import com.enterprise.kb.common.event.DocumentChunksChangedEvent;
import com.enterprise.kb.vector.dto.SearchHit;
import com.enterprise.kb.vector.dto.SearchResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.List;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 检索缓存测试（TestContainers 起真实 Redis）。
 *
 * <p>重点验证四件事，每一件都是"错了很难发现"的类型：</p>
 * <ol>
 *     <li><b>key 与可见范围绑定</b>：权限范围不同必须 key 不同，
 *         否则缓存会成为越权读取的后门；</li>
 *     <li><b>只缓存非空结果</b>：否则"刚上传完文档却还搜不到"的问题会挂到 TTL 过期为止；</li>
 *     <li><b>文档变更整体失效</b>：代际号一变，旧 key 立即不可达；</li>
 *     <li><b>Redis 故障降级为未命中</b>：缓存是加速手段，不能把检索本身拖挂。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@Testcontainers
@org.junit.jupiter.api.Tag("integration")
class RetrievalCacheTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
            .withExposedPorts(6379);

    private static LettuceConnectionFactory connectionFactory;
    private static StringRedisTemplate redisTemplate;

    private RetrievalCache cache;

    @BeforeAll
    static void initRedis() {
        connectionFactory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        connectionFactory.afterPropertiesSet();
        redisTemplate = new StringRedisTemplate(connectionFactory);
        redisTemplate.afterPropertiesSet();
    }

    @AfterAll
    static void closeRedis() {
        if (connectionFactory != null) {
            connectionFactory.destroy();
        }
    }

    @BeforeEach
    void setUp() {
        Objects.requireNonNull(redisTemplate.getConnectionFactory()).getConnection().serverCommands().flushAll();
        ObjectMapper mapper = JsonMapper.builder().addModule(new JavaTimeModule()).build();
        cache = new RetrievalCache(redisTemplate, mapper);
        ReflectionTestUtils.setField(cache, "enabled", true);
        ReflectionTestUtils.setField(cache, "ttlSeconds", 300L);
        ReflectionTestUtils.setField(cache, "maxHits", 20);
        ReflectionTestUtils.setField(cache, "keyPrefix", "kb:cache:retrieval:");
    }

    // ==================================================================
    // key 语义
    // ==================================================================

    @Test
    @DisplayName("同参数 key 稳定；可见范围、查询、topK 任一不同则 key 必须不同")
    void keyShouldDependOnScopeAndQuery() {
        String base = cache.buildKey("年假有几天", List.of(1L, 2L), null, 5, null);

        assertThat(cache.buildKey("年假有几天", List.of(1L, 2L), null, 5, null))
                .as("同参数必须命中同一个 key").isEqualTo(base);
        assertThat(cache.buildKey("年假有几天", List.of(2L, 1L), null, 5, null))
                .as("可见范围集合相同但顺序不同，也应命中同一个 key").isEqualTo(base);
        assertThat(cache.buildKey("年假有几天", List.of(1L), null, 5, null))
                .as("可见范围不同必须 key 不同：否则权限变化会命中旧结果（越权）").isNotEqualTo(base);
        assertThat(cache.buildKey("事假有几天", List.of(1L, 2L), null, 5, null)).isNotEqualTo(base);
        assertThat(cache.buildKey("年假有几天", List.of(1L, 2L), null, 10, null)).isNotEqualTo(base);
        assertThat(cache.buildKey("年假有几天", List.of(1L, 2L), List.of(2L), 5, null)).isNotEqualTo(base);
        assertThat(cache.buildKey("年假有几天", List.of(1L, 2L), null, 5, 0.15)).isNotEqualTo(base);
        assertThat(cache.buildKey("  年假有几天  ", List.of(1L, 2L), null, 5, null))
                .as("查询文本应规范化，避免多一个空格就miss").isEqualTo(base);
    }

    @Test
    @DisplayName("key 应带前缀并做哈希，不把查询原文写进 keyspace")
    void keyShouldBeHashed() {
        String key = cache.buildKey("内部机密项目的预算金额是多少", List.of(1L), null, 5, null);

        assertThat(key).startsWith("kb:cache:retrieval:");
        assertThat(key).doesNotContain("机密");
        assertThat(key.length()).isLessThan(80);
    }

    @Test
    @DisplayName("缓存关闭时不产生 key，读取也直接未命中")
    void disabledCacheShouldBeTransparent() {
        ReflectionTestUtils.setField(cache, "enabled", false);

        assertThat(cache.buildKey("年假有几天", List.of(1L), null, 5, null)).isNull();
        assertThat(cache.get(null)).isEmpty();
    }

    // ==================================================================
    // 读写
    // ==================================================================

    @Test
    @DisplayName("写入后应能原样读回（正文、分数、文档名、偏移都保留）")
    void shouldRoundTripHits() {
        SearchResponse response = response("年假有几天", List.of(1L));
        String key = cache.buildKey("年假有几天", List.of(1L), null, 5, null);

        cache.put(key, response);

        RetrievalCache.CachedRetrieval cached = cache.get(key).orElseThrow();
        SearchResponse restored = cached.toResponse("年假有几天", 0L);
        assertThat(restored.getSearchedKbIds()).containsExactly(1L);
        assertThat(restored.getHitCount()).isEqualTo(1);
        SearchHit hit = restored.getHits().get(0);
        assertThat(hit.getChunkId()).isEqualTo(1001L);
        assertThat(hit.getDocName()).isEqualTo("年假制度.txt");
        assertThat(hit.getContent()).contains("五天带薪年假");
        assertThat(hit.getCharStart()).isEqualTo(10);
        assertThat(hit.getCharEnd()).isEqualTo(60);
        assertThat(hit.getScore()).isNotNull();
        assertThat(restored.getElapsedMs()).as("命中缓存的耗时由调用方重新计时").isZero();
    }

    @Test
    @DisplayName("写入后应设置 TTL（Redis 为 volatile-lru，无 TTL 的键永不被淘汰）")
    void shouldSetTtlOnWrite() {
        String key = cache.buildKey("年假有几天", List.of(1L), null, 5, null);
        cache.put(key, response("年假有几天", List.of(1L)));

        assertThat(redisTemplate.getExpire(key)).isPositive();
    }

    @Test
    @DisplayName("空结果不写缓存：否则新文档入库后仍会一直搜不到")
    void emptyResultShouldNotBeCached() {
        String key = cache.buildKey("查不到的问题", List.of(1L), null, 5, null);
        SearchResponse empty = SearchResponse.builder()
                .query("查不到的问题")
                .provider("hashing")
                .dimension(1024)
                .searchedKbIds(List.of(1L))
                .topK(5)
                .hitCount(0)
                .elapsedMs(12L)
                .hits(List.of())
                .build();

        cache.put(key, empty);

        assertThat(cache.get(key)).as("空结果必须每次都重新检索").isEmpty();
    }

    @Test
    @DisplayName("命中数超过上限时应按上限裁剪，避免超大响应占用内存")
    void shouldLimitCachedHits() {
        ReflectionTestUtils.setField(cache, "maxHits", 2);
        SearchResponse response = SearchResponse.builder()
                .query("q").provider("hashing").dimension(1024).searchedKbIds(List.of(1L))
                .topK(5).hitCount(3).elapsedMs(9L)
                .hits(List.of(hit(1L), hit(2L), hit(3L)))
                .build();

        String key = cache.buildKey("q", List.of(1L), null, 5, null);
        cache.put(key, response);

        assertThat(cache.get(key).orElseThrow().hits()).hasSize(2);
    }

    // ==================================================================
    // 失效
    // ==================================================================

    @Test
    @DisplayName("文档切片变更后，同一查询的 key 必须改变（旧缓存整体失效）")
    void documentChangeShouldInvalidateCache() {
        String query = "年假有几天";
        String key = cache.buildKey(query, List.of(1L), null, 5, null);
        cache.put(key, response(query, List.of(1L)));
        assertThat(cache.get(key)).isPresent();

        cache.onDocumentChunksChanged(new DocumentChunksChangedEvent(9L, 1L,
                DocumentChunksChangedEvent.ChangeType.REPLACED));

        String afterChange = cache.buildKey(query, List.of(1L), null, 5, null);
        assertThat(afterChange).as("代际号参与 key 计算，变更后 key 必须不同").isNotEqualTo(key);
        assertThat(cache.get(afterChange)).as("新 key 下没有缓存，会重新检索").isEmpty();
        assertThat(cache.get(key))
                .as("旧 key 不做 SCAN+DEL，而是失去引用后由 TTL 回收（一次 INCR 换掉全量删除）")
                .isPresent();
    }

    // ==================================================================
    // 故障降级
    // ==================================================================

    @Test
    @DisplayName("Redis 不可用时读取降级为未命中，不抛异常")
    void shouldDegradeWhenRedisUnavailable() {
        LettuceConnectionFactory brokenFactory = new LettuceConnectionFactory("127.0.0.1", 6399);
        brokenFactory.afterPropertiesSet();
        StringRedisTemplate broken = new StringRedisTemplate(brokenFactory);
        broken.afterPropertiesSet();
        try {
            RetrievalCache brokenCache = new RetrievalCache(broken, new ObjectMapper());
            ReflectionTestUtils.setField(brokenCache, "enabled", true);
            ReflectionTestUtils.setField(brokenCache, "ttlSeconds", 60L);
            ReflectionTestUtils.setField(brokenCache, "maxHits", 20);
            ReflectionTestUtils.setField(brokenCache, "keyPrefix", "kb:cache:retrieval:");

            assertThat(brokenCache.get("kb:cache:retrieval:any")).isEmpty();
            // 写入失败也必须静默：缓存不能把检索本身拖挂
            brokenCache.put("kb:cache:retrieval:any", response("q", List.of(1L)));
            brokenCache.invalidateAll();
        } finally {
            brokenFactory.destroy();
        }
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    /**
     * 构造一条检索响应。
     *
     * @param query 查询文本
     * @param scope 检索范围
     * @return 响应
     */
    private SearchResponse response(String query, List<Long> scope) {
        return SearchResponse.builder()
                .query(query)
                .provider("hashing")
                .dimension(1024)
                .searchedKbIds(scope)
                .topK(5)
                .hitCount(1)
                .elapsedMs(33L)
                .hits(List.of(hit(1001L)))
                .build();
    }

    /**
     * 构造一条命中项。
     *
     * @param chunkId 切片ID
     * @return 命中项
     */
    private SearchHit hit(Long chunkId) {
        return SearchHit.builder()
                .chunkId(chunkId)
                .chunkIndex(0)
                .score(0.83f)
                .content("入职满一年可享受五天带薪年假")
                .charStart(10)
                .charEnd(60)
                .docId(2001L)
                .docName("年假制度.txt")
                .kbId(1L)
                .kbName("企业制度库")
                .build();
    }
}
