package com.enterprise.kb.rag.caching.layer.index;

import jakarta.validation.Validation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-31】知识库反向索引配置层单测。
 *
 * <p>覆盖：默认值、Environment 绑定、JSR380 边界、跨字段约束、总开关关闭跳子项、
 * 合法热刷新、非法热刷新保留旧快照。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-31 知识库反向索引配置")
@org.junit.jupiter.api.Tag("unit")
class RagCacheKbIndexConfigTest {

    private RagCacheKbIndexValidator validator;

    @BeforeEach
    void setUp() {
        validator = new RagCacheKbIndexValidator(Validation.buildDefaultValidatorFactory().getValidator());
    }

    @Test
    @DisplayName("TC-KI1 默认配置合法且关闭")
    void defaultsAreValidAndDisabled() {
        RagCacheKbIndexConfigService service = new RagCacheKbIndexConfigService(new MockEnvironment(), validator);
        RagCacheKbIndexConfig config = service.current();
        assertThat(config.enable()).isFalse();
        assertThat(config.indexMaxEntryPerKb()).isEqualTo(5000);
        assertThat(config.indexTotalMaxSize()).isEqualTo(50000);
        assertThat(config.indexCleanupIntervalMs()).isEqualTo(30_000L);
        assertThat(service.enabled()).isFalse();
    }

    @Test
    @DisplayName("TC-KI2 启动从 Environment 绑定")
    void loadsFromEnvironment() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("kb.rag.cache-kb-index.enable", "true")
                .withProperty("kb.rag.cache-kb-index.index-max-entry-per-kb", "1000")
                .withProperty("kb.rag.cache-kb-index.index-total-max-size", "20000")
                .withProperty("kb.rag.cache-kb-index.index-cleanup-interval-ms", "5000");
        RagCacheKbIndexConfigService service = new RagCacheKbIndexConfigService(env, validator);
        RagCacheKbIndexConfig config = service.current();
        assertThat(config.enable()).isTrue();
        assertThat(config.indexMaxEntryPerKb()).isEqualTo(1000);
        assertThat(config.indexTotalMaxSize()).isEqualTo(20000);
        assertThat(config.indexCleanupIntervalMs()).isEqualTo(5000L);
    }

    @Test
    @DisplayName("TC-KI3 单库上限低于下界被拒绝")
    void perKbBelowLowerBoundRejected() {
        RagCacheKbIndexValidator.Result result = validator.validate(props(true, 0, 50000, 30000L));
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("indexMaxEntryPerKb");
    }

    @Test
    @DisplayName("TC-KI4 全局上限小于单库上限被拒绝（跨字段）")
    void totalSmallerThanPerKbRejected() {
        RagCacheKbIndexValidator.Result result = validator.validate(props(true, 5000, 1000, 30000L));
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("indexTotalMaxSize");
    }

    @Test
    @DisplayName("TC-KI5 关闭时子项不校验")
    void disabledSkipsChildValidation() {
        assertThat(validator.validate(props(false, 0, 1, 1L)).valid()).isTrue();
    }

    @Test
    @DisplayName("TC-KI6 合法热刷新生效")
    void validHotRefreshApplied() {
        RagCacheKbIndexConfigService service = new RagCacheKbIndexConfigService(new MockEnvironment(), validator);
        assertThat(service.reload(props(true, 2000, 40000, 10_000L), "unit-test")).isTrue();
        assertThat(service.current().enable()).isTrue();
        assertThat(service.current().indexMaxEntryPerKb()).isEqualTo(2000);
        assertThat(service.view()).containsEntry("refreshSuccessCount", 1L);
    }

    @Test
    @DisplayName("TC-KI7 非法热刷新保留旧快照")
    void invalidHotRefreshKeepsPrevious() {
        RagCacheKbIndexConfigService service = new RagCacheKbIndexConfigService(new MockEnvironment(), validator);
        assertThat(service.reload(props(true, 3000, 60000, 20_000L), "good")).isTrue();
        assertThat(service.reload(props(true, 0, 60000, 20_000L), "bad")).isFalse();
        RagCacheKbIndexConfig current = service.current();
        assertThat(current.indexMaxEntryPerKb()).isEqualTo(3000);
        assertThat(current.indexTotalMaxSize()).isEqualTo(60000);
        Map<String, Object> view = service.view();
        assertThat(view).containsEntry("refreshFailCount", 1L);
        assertThat(view.get("lastRefreshResult")).isEqualTo("fail");
    }

    private RagCacheKbIndexProperties props(boolean enable, int perKb, int total, long interval) {
        RagCacheKbIndexProperties properties = new RagCacheKbIndexProperties();
        properties.setEnable(enable);
        properties.setIndexMaxEntryPerKb(perKb);
        properties.setIndexTotalMaxSize(total);
        properties.setIndexCleanupIntervalMs(interval);
        return properties;
    }
}
