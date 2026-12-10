package com.enterprise.kb.rag;

import com.enterprise.kb.rag.caching.CachedRetrieval;
import com.enterprise.kb.rag.caching.RagCacheKey;
import com.enterprise.kb.rag.caching.RagCacheProperties;
import com.enterprise.kb.rag.service.RagCacheService;
import com.enterprise.kb.rag.dto.RagChunk;
import com.enterprise.kb.rag.mapper.RagCacheMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 【P3-02】检索结果缓存服务单元测试（真实 Redis，独立 key 前缀避免污染业务缓存）。
 *
 * <p>覆盖：query 归一化与 key 结构、短 query/开关跳过、命中与未命中、
 * 内容指纹变化自动失效、按知识库清理、全量清空、容量上限淘汰。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.rag.trace.enabled=false",
        "kb.rag.cache.key-prefix=kb:rag:cache:test",
        "kb.rag.cache.ttl-seconds=120",
        "kb.rag.cache.min-query-length=4",
        "kb.rag.cache.max-entries=2"
})
@DisplayName("P3-02：RAG 检索缓存服务")
@org.junit.jupiter.api.Tag("integration")
class RagCacheServiceTest {

    private static final long USER = 42L;
    private static final long KB_A = 9001L;
    private static final long KB_B = 9002L;

    @Autowired
    private org.springframework.data.redis.core.StringRedisTemplate redisTemplate;

    private RagCacheProperties properties;
    private RagCacheMapper cacheMapper;
    private RagCacheService cacheService;

    @BeforeEach
    void setUp() {
        properties = new RagCacheProperties();
        properties.setKeyPrefix("kb:rag:cache:test");
        properties.setMaxEntries(2);
        properties.setMinQueryLength(4);
        properties.setTtlSeconds(120L);
        properties.setContentVersionCheck(true);
        cacheMapper = mock(RagCacheMapper.class);
        when(cacheMapper.documentFingerprint(any())).thenReturn("1:20260101000000:1");
        when(cacheMapper.chunkFingerprint(any())).thenReturn("1:20260101000000:1");
        cacheService = new RagCacheService(redisTemplate, new ObjectMapper(), properties, cacheMapper);
        cacheService.clearAll();
    }

    /**
     * 构造缓存值。
     *
     * @param kbId 知识库ID
     * @return 缓存值
     */
    private CachedRetrieval value(long kbId) {
        return CachedRetrieval.builder()
                .searchedKbIds(List.of(kbId))
                .candidateCount(3)
                .contexts(List.of(RagChunk.builder().chunkId(1L).docId(2L).kbId(kbId)
                        .content("年假制度内容").score(0.9).build()))
                .filteredCount(0)
                .estimatedTokens(6)
                .vectorMs(20L)
                .rerankMs(3L)
                .cachedAt(System.currentTimeMillis())
                .contentVersion(cacheService.contentVersion(List.of(kbId)))
                .build();
    }

    @Test
    @DisplayName("TC-C1：归一化只用于 key（大小写/多余空格等价），太短或关闭开关时不缓存")
    void shouldNormalizeQueryForKeyOnly() {
        assertThat(RagCacheKey.normalize("  年假   有几天 ")).isEqualTo("年假 有几天");
        assertThat(RagCacheKey.normalize("Annual Leave")).isEqualTo("annual leave");

        String k1 = cacheService.keyOf(USER, List.of(KB_A), "  年假   有几天 ");
        String k2 = cacheService.keyOf(USER, List.of(KB_A), "年假 有几天");
        assertThat(k1).isEqualTo(k2).startsWith("kb:rag:cache:test:" + USER + ":");

        assertThat(cacheService.cacheable("年假 有几天")).isTrue();
        assertThat(cacheService.cacheable("年假")).as("短于 min-query-length").isFalse();
        assertThat(cacheService.cacheable("   ")).isFalse();

        properties.setEnabled(false);
        assertThat(cacheService.cacheable("年假 有几天")).as("开关关闭即旁路").isFalse();
        assertThat(cacheService.get(USER, List.of(KB_A), "年假 有几天")).isEmpty();
    }

    @Test
    @DisplayName("TC-C2：范围哈希对顺序不敏感；不同用户/不同范围互不干扰")
    void shouldHashScopeOrderInsensitively() {
        assertThat(RagCacheKey.scopeHash(List.of(KB_A, KB_B)))
                .isEqualTo(RagCacheKey.scopeHash(List.of(KB_B, KB_A)));
        assertThat(RagCacheKey.scopeHash(null)).isEqualTo(RagCacheKey.SCOPE_ALL);
        assertThat(cacheService.keyOf(USER, List.of(KB_A, KB_B), "年假 有几天"))
                .isNotEqualTo(cacheService.keyOf(USER + 1, List.of(KB_A, KB_B), "年假 有几天"));
    }

    @Test
    @DisplayName("TC-C3：写入后可命中并原样取回；其他用户不共享缓存")
    void shouldHitAfterPut() {
        cacheService.put(USER, List.of(KB_A), "年假 有几天", value(KB_A));

        Optional<CachedRetrieval> hit = cacheService.get(USER, List.of(KB_A), "年假 有几天");
        assertThat(hit).isPresent();
        assertThat(hit.get().getContexts()).hasSize(1);
        assertThat(hit.get().getEstimatedTokens()).isEqualTo(6);
        assertThat(hit.get().getCandidateCount()).isEqualTo(3);

        assertThat(cacheService.get(USER + 1, List.of(KB_A), "年假 有几天")).as("用户维度隔离").isEmpty();
        assertThat(cacheService.get(USER, List.of(KB_A, KB_B), "年假 有几天")).as("范围维度隔离").isEmpty();
    }

    @Test
    @DisplayName("TC-C4：内容指纹变化 → 自动失效（按未命中返回并删除该 key）")
    void shouldInvalidateWhenContentChanges() {
        cacheService.put(USER, List.of(KB_A), "年假 有几天", value(KB_A));
        assertThat(cacheService.get(USER, List.of(KB_A), "年假 有几天")).isPresent();

        // 模拟：文档/切片发生变化（指纹不同）
        when(cacheMapper.documentFingerprint(any())).thenReturn("2:20260102000000:9");
        assertThat(cacheService.get(USER, List.of(KB_A), "年假 有几天")).isEmpty();
        assertThat(cacheService.evictedCount()).isGreaterThanOrEqualTo(1);

        // 失效后 key 已被删除：恢复指纹也不该再命中（需要重新检索写入）
        when(cacheMapper.documentFingerprint(any())).thenReturn("1:20260101000000:1");
        assertThat(cacheService.get(USER, List.of(KB_A), "年假 有几天")).isEmpty();
    }

    @Test
    @DisplayName("TC-C5：按知识库清理只清该库条目；全量清空清掉所有条目")
    void shouldEvictByKbAndClearAll() {
        cacheService.put(USER, List.of(KB_A), "年假 有几天", value(KB_A));
        cacheService.put(USER, List.of(KB_B), "事假 有几天", value(KB_B));
        assertThat(cacheService.entryCount()).isEqualTo(2);

        long removed = cacheService.evictByKb(KB_A);
        assertThat(removed).isEqualTo(1);
        assertThat(cacheService.get(USER, List.of(KB_A), "年假 有几天")).isEmpty();
        assertThat(cacheService.get(USER, List.of(KB_B), "事假 有几天")).as("其它库不受影响").isPresent();

        long all = cacheService.clearAll();
        assertThat(all).isGreaterThanOrEqualTo(1);
        assertThat(cacheService.entryCount()).isZero();
    }

    @Test
    @DisplayName("TC-C6：容量上限保护（max-entries=2 时超出的最旧条目被淘汰）")
    void shouldTrimToCapacity() {
        cacheService.put(USER, List.of(KB_A), "年假 有几天", value(KB_A));
        cacheService.put(USER, List.of(KB_A), "事假 有几天", value(KB_A));
        cacheService.put(USER, List.of(KB_A), "病假 有几天", value(KB_A));

        assertThat(cacheService.entryCount()).as("不超过上限").isLessThanOrEqualTo(2);
        assertThat(cacheService.indexedKeys()).hasSizeLessThanOrEqualTo(2);
    }
}
