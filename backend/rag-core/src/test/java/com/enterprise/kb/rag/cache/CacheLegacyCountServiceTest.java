package com.enterprise.kb.rag.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.enterprise.kb.rag.caching.RagCacheProperties;
import com.enterprise.kb.rag.caching.layer.RagCacheConfig;
import com.enterprise.kb.rag.caching.layer.RagCacheConfigService;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.Cursor.CursorId;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 【P5-02】旧版本缓存 key 清点服务单测。
 *
 * <p>覆盖三件容易出错的事：<b>代际判定</b>（{@code kb:rag:cache:*} 会把 layer 一起扫出来）、
 * <b>样例夹取</b>（limit 无上限会让响应体爆炸）、<b>只读契约</b>
 * （dry-run 阶段绝不出现删除动作，删除只在脚本里）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("P5-02 旧缓存清点服务")
class CacheLegacyCountServiceTest {

    private static final String LEGACY_KEY = "kb:rag:cache:7:abc123-0123456789abcdef:annual";

    private static final String LAYER_KEY = "kb:rag:cache:layer:7:abc123-0123456789abcdef:annual";

    /** 构造被测服务，redis 用固定内容的游标替身。 */
    private static CacheLegacyCountService service(String... keys) {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        when(template.scan(any(ScanOptions.class))).thenReturn(new FixedCursor(List.of(keys)));

        RagCacheProperties legacyProperties = new RagCacheProperties();
        RagCacheConfigService configService = mock(RagCacheConfigService.class);
        RagCacheConfig config = mock(RagCacheConfig.class);
        when(config.redisPrefix()).thenReturn("kb:rag:cache:layer");
        when(configService.getCurrentConfig()).thenReturn(config);
        return new CacheLegacyCountService(template, legacyProperties, configService);
    }

    /** 取响应里的样例列表（返回体是 Map，需要一次性收窄类型）。 */
    @SuppressWarnings("unchecked")
    private static List<String> samples(Map<String, Object> data) {
        Object value = data.get("samples");
        return value == null ? List.of() : (List<String>) value;
    }

    @Test
    @DisplayName("代际归一化：空/非法回落 2，layer 别名归一为 3")
    void generationNormalization() {
        CacheLegacyCountService service = service();

        assertThat(service.normalizeGeneration(null)).isEqualTo("2");
        assertThat(service.normalizeGeneration("  ")).isEqualTo("2");
        assertThat(service.normalizeGeneration("legacy")).isEqualTo("2");
        assertThat(service.normalizeGeneration("3")).isEqualTo("3");
        assertThat(service.normalizeGeneration("LAYER")).isEqualTo("3");
        assertThat(service.normalizeGeneration("bogus")).isEqualTo("2");
    }

    @Test
    @DisplayName("默认前缀按代际区分：2=kb:rag:cache:*，3=kb:rag:cache:layer:*")
    void defaultPatterns() {
        CacheLegacyCountService service = service();

        assertThat(service.defaultPattern("2")).isEqualTo("kb:rag:cache:*");
        assertThat(service.defaultPattern("3")).isEqualTo("kb:rag:cache:layer:*");
    }

    @Test
    @DisplayName("代际隔离：前缀重叠时 layer key 不计入 legacy 统计")
    void layerKeysAreExcludedFromLegacyCount() {
        Map<String, Object> legacy = service(LEGACY_KEY, LAYER_KEY).count("2", null, 10);
        Map<String, Object> layer = service(LEGACY_KEY, LAYER_KEY).count("3", null, 10);

        assertThat(legacy).containsEntry("matched", 1).containsEntry("scanned", 2);
        assertThat(samples(legacy)).containsExactly(LEGACY_KEY);
        assertThat(layer).containsEntry("matched", 1);
        assertThat(samples(layer)).containsExactly(LAYER_KEY);
    }

    @Test
    @DisplayName("返回体标注估算口径，并提示删除走脚本")
    void responseIsExplicitlyEstimated() {
        Map<String, Object> data = service(LEGACY_KEY).count("2", null, 10);

        assertThat(data).containsEntry("estimated", true)
                .containsEntry("capped", false)
                .containsEntry("generation", "2")
                .containsEntry("pattern", "kb:rag:cache:*");
        assertThat(data.get("note").toString()).contains("SCAN");
        assertThat(data.get("deleteHint").toString()).contains("cache-legacy-purge.sh");
    }

    @Test
    @DisplayName("样例条数夹取：0/负数取默认 200，超上限收敛到 1000")
    void sampleLimitIsClamped() {
        assertThat(service(LEGACY_KEY).count("2", null, 0)).containsEntry("sampleLimit", 200);
        assertThat(service(LEGACY_KEY).count("2", null, -5)).containsEntry("sampleLimit", 200);
        assertThat(service(LEGACY_KEY).count("2", null, 5000)).containsEntry("sampleLimit", 1000);
    }

    @Test
    @DisplayName("前缀可覆盖：自定义 pattern 原样回显并用于扫描")
    void patternCanBeOverridden() {
        Map<String, Object> data = service(LEGACY_KEY).count("2", "kb:rag:cache:legacy:*", 10);

        assertThat(data).containsEntry("pattern", "kb:rag:cache:legacy:*");
    }

    @Test
    @DisplayName("空结果：matched=0 且 samples 为空，不抛异常")
    void emptyResultIsSafe() {
        Map<String, Object> data = service().count("2", null, 10);

        assertThat(data).containsEntry("matched", 0).containsEntry("scanned", 0);
        assertThat(samples(data)).isEmpty();
    }

    /**
     * 固定内容的游标替身。
     *
     * <p>为什么不用 Mockito 连打 {@code thenReturn(a, b, c)}：游标是按调用次数推进的状态机，
     * 用参数序列拼出来的替身一旦元素个数与调用次数不匹配就会抛
     * {@code ArrayIndexOutOfBoundsException}（本用例第一版就这么挂的），
     * 而且 inside {@code when(...)} 里再 {@code mock()} 还会触发 {@code UnfinishedStubbing}。
     * 一个只有十几行的真实迭代器反而更稳。</p>
     */
    private static final class FixedCursor implements Cursor<String> {

        private final List<String> keys;

        private int index;

        private boolean closed;

        private FixedCursor(List<String> keys) {
            this.keys = keys;
        }

        @Override
        public CursorId getId() {
            return CursorId.of(index);
        }

        @Override
        public long getCursorId() {
            return index;
        }

        @Override
        public long getPosition() {
            return index;
        }

        @Override
        public boolean isClosed() {
            return closed;
        }

        @Override
        public boolean hasNext() {
            return index < keys.size();
        }

        @Override
        public String next() {
            return keys.get(index++);
        }

        @Override
        public void remove() {
            throw new UnsupportedOperationException("remove");
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
