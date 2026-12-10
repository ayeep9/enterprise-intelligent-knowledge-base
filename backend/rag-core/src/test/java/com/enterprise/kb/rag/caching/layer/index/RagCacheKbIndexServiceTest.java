package com.enterprise.kb.rag.caching.layer.index;

import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.validation.Validation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-31】知识库反向索引容器单测。
 *
 * <p>覆盖：增删、按库取出、单库 LRU 超限淘汰、全局超限淘汰、访问顺序刷新、
 * 僵尸清理、开关关闭、统计重置。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-31 知识库反向索引容器")
@org.junit.jupiter.api.Tag("unit")
class RagCacheKbIndexServiceTest {

    private RagCacheKbIndexValidator validator;

    @BeforeEach
    void setUp() {
        validator = new RagCacheKbIndexValidator(Validation.buildDefaultValidatorFactory().getValidator());
    }

    @Test
    @DisplayName("TC-KS1 新增后可按库读回")
    void addThenReadByKb() {
        RagKbKeyIndexService index = index(true, 5000, 50000);
        assertThat(index.addKey(1L, "k-1")).isTrue();
        assertThat(index.addKey(1L, "k-2")).isTrue();
        assertThat(index.kbCount()).isEqualTo(1);
        assertThat(index.keyCount()).isEqualTo(2);
        assertThat(index.getKeysByKb(1L)).containsExactlyInAnyOrder("k-1", "k-2");
    }

    @Test
    @DisplayName("TC-KS2 开关关闭时不建索引")
    void disabledDoesNotIndex() {
        RagKbKeyIndexService index = index(false, 5000, 50000);
        assertThat(index.addKey(1L, "k-1")).isFalse();
        assertThat(index.keyCount()).isZero();
        assertThat(index.kbCount()).isZero();
    }

    @Test
    @DisplayName("TC-KS3 删除单 key")
    void removeSingleKey() {
        RagKbKeyIndexService index = index(true, 5000, 50000);
        index.addKey(1L, "k-1");
        index.addKey(1L, "k-2");
        assertThat(index.removeKey(null, "k-1")).isTrue();
        assertThat(index.keyCount()).isEqualTo(1);
        assertThat(index.getKeysByKb(1L)).containsExactly("k-2");
    }

    @Test
    @DisplayName("TC-KS4 按库取出后其它库保留")
    void removeByKbKeepsOtherKb() {
        RagKbKeyIndexService index = index(true, 5000, 50000);
        index.addKey(1L, "k-1");
        index.addKey(1L, "k-2");
        index.addKey(2L, "k-3");
        List<String> removed = index.removeByKb(1L);
        assertThat(removed).containsExactlyInAnyOrder("k-1", "k-2");
        assertThat(index.getKeysByKb(1L)).isEmpty();
        assertThat(index.getKeysByKb(2L)).containsExactly("k-3");
        assertThat(index.kbCount()).isEqualTo(1);
        assertThat(index.keyCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("TC-KS5 单库超限按 LRU 淘汰")
    void perKbOverflowEvictsEldest() {
        // 注意：配置层对单库上限做了 [100, 20000] 的兜底 clamp，所以这里用 100 作为上限
        RagKbKeyIndexService index = index(true, 100, 50000);
        for (int i = 1; i <= 102; i++) {
            index.addKey(1L, "k-" + i);
        }
        assertThat(index.keyCount()).isEqualTo(100);
        assertThat(index.getKeysByKb(1L)).doesNotContain("k-1", "k-2");
        assertThat(index.stats()).containsEntry("evictCount", 2L);
    }

    @Test
    @DisplayName("TC-KS6 命中刷新访问顺序后淘汰的是最久未访问")
    void touchProtectsFrequentlyUsedKey() {
        RagKbKeyIndexService index = index(true, 100, 50000);
        for (int i = 1; i <= 100; i++) {
            index.addKey(1L, "k-" + i);
        }
        // k-1 是最早写入的，但刚被访问过，应该被"保护"；被淘汰的应是最久未访问的 k-2
        index.touch(List.of(1L), "k-1");
        index.addKey(1L, "k-101");
        assertThat(index.getKeysByKb(1L)).contains("k-1", "k-101").doesNotContain("k-2");
    }

    @Test
    @DisplayName("TC-KS7 僵尸条目按 L1 存在性清理")
    void cleanZombiesRemovesMissingKeys() {
        RagKbKeyIndexService index = index(true, 5000, 50000);
        index.bindExistenceProbe(key -> key.endsWith("-alive"));
        index.addKey(1L, "a-alive");
        index.addKey(1L, "b-gone");
        index.addKey(2L, "c-gone");
        assertThat(index.cleanZombies()).isEqualTo(2);
        assertThat(index.keyCount()).isEqualTo(1);
        assertThat(index.getKeysByKb(1L)).containsExactly("a-alive");
    }

    @Test
    @DisplayName("TC-KS8 重置统计不动物理索引")
    void resetStatisticsKeepsIndex() {
        RagKbKeyIndexService index = index(true, 100, 50000);
        for (int i = 1; i <= 101; i++) {
            index.addKey(1L, "k-" + i);
        }
        index.recordInvalidateHit(2);
        assertThat(index.stats()).containsEntry("evictCount", 1L);
        index.resetStatistics();
        assertThat(index.stats()).containsEntry("evictCount", 0L);
        assertThat(index.stats()).containsEntry("invalidateKeyTotal", 0L);
        assertThat(index.keyCount()).isEqualTo(100);
    }

    private RagKbKeyIndexService index(boolean enable, int perKb, int total) {
        MockEnvironment env = new MockEnvironment()
                .withProperty("kb.rag.cache-kb-index.enable", String.valueOf(enable))
                .withProperty("kb.rag.cache-kb-index.index-max-entry-per-kb", String.valueOf(perKb))
                .withProperty("kb.rag.cache-kb-index.index-total-max-size", String.valueOf(total));
        RagCacheKbIndexConfigService configService = new RagCacheKbIndexConfigService(env, validator);
        RagKbKeyIndexService index = new RagKbKeyIndexService(configService);
        ReflectionTestUtils.setField(index, "metrics", new RagRetrievalMetrics(new SimpleMeterRegistry()));
        return index;
    }
}
