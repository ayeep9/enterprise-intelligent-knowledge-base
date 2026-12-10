package com.enterprise.kb.rag.caching.layer.pubsub;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.validation.Validation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/**
 * 【P3-30】L1 失效广播配置层单测：校验边界、启动快照、热刷新（合法/非法）。
 *
 * <p>要点：配置类刻意不加 {@code @Component}、不加类级 {@code @Validated}，
 * 校验统一走 {@link RagCachePubSubValidator}，这样"非法配置"才会落到
 * "保留上一版快照"的兜底分支，而不是在绑定阶段把 Bean 创建打挂。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-30 L1 失效广播配置")
@org.junit.jupiter.api.Tag("unit")
class RagCachePubSubConfigTest {

    private static RagCachePubSubValidator validator() {
        return new RagCachePubSubValidator(Validation.buildDefaultValidatorFactory().getValidator());
    }

    private static RagCachePubSubProperties props(boolean enable, String channelName, int threads,
                                                  long decodeTimeoutMs) {
        RagCachePubSubProperties properties = new RagCachePubSubProperties();
        properties.setEnable(enable);
        properties.setChannelName(channelName);
        properties.setMaxListenerThread(threads);
        properties.setMessageDecodeTimeoutMs(decodeTimeoutMs);
        return properties;
    }

    private static MockEnvironment environment(boolean enable, boolean ignoreSelf, int threads,
                                               long decodeTimeoutMs) {
        MockEnvironment environment = new MockEnvironment();
        environment.setProperty("kb.rag.cache-pubsub.enable", String.valueOf(enable));
        environment.setProperty("kb.rag.cache-pubsub.channel-name", "kb:rag:cache:invalidate:broadcast");
        environment.setProperty("kb.rag.cache-pubsub.local-ignore-self", String.valueOf(ignoreSelf));
        environment.setProperty("kb.rag.cache-pubsub.max-listener-thread", String.valueOf(threads));
        environment.setProperty("kb.rag.cache-pubsub.message-decode-timeout-ms",
                String.valueOf(decodeTimeoutMs));
        return environment;
    }

    @Test
    @DisplayName("TC-PS1 默认配置合法且关闭")
    void defaultConfigValid() {
        RagCachePubSubProperties properties = new RagCachePubSubProperties();
        assertThat(validator().validate(properties).valid()).isTrue();
        assertThat(properties.enabled()).isFalse();
        assertThat(properties.safeChannelName()).isEqualTo("kb:rag:cache:invalidate:broadcast");
        assertThat(properties.safeMaxListenerThread()).isEqualTo(4);
        assertThat(properties.safeMessageDecodeTimeoutMs()).isEqualTo(200L);
        assertThat(RagCachePubSubConfig.defaults().summary()).contains("enable=false");
    }

    @Test
    @DisplayName("TC-PS2 启动快照从 Environment 绑定")
    void snapshotFromEnvironment() {
        RagCachePubSubConfigService service = new RagCachePubSubConfigService(
                environment(true, false, 6, 400L), validator());
        assertThat(service.enabled()).isTrue();
        assertThat(service.current().enable()).isTrue();
        assertThat(service.current().localIgnoreSelf()).isFalse();
        assertThat(service.current().maxListenerThread()).isEqualTo(6);
        assertThat(service.current().messageDecodeTimeoutMs()).isEqualTo(400L);
        assertThat(service.view()).containsEntry("prefix", RagCachePubSubConfigService.PREFIX);
    }

    @Test
    @DisplayName("TC-PS3 监听线程数 0 被拒绝")
    void zeroListenerThreadRejected() {
        RagCachePubSubValidator.Result result = validator()
                .validate(props(true, "kb:rag:cache:invalidate:broadcast", 0, 200L));
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("maxListenerThread");
    }

    @Test
    @DisplayName("TC-PS4 监听线程数超过 16 被拒绝")
    void tooManyListenerThreadRejected() {
        RagCachePubSubValidator.Result result = validator()
                .validate(props(true, "kb:rag:cache:invalidate:broadcast", 17, 200L));
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("maxListenerThread").contains("16");
    }

    @Test
    @DisplayName("TC-PS5 解码阈值越界被拒绝")
    void decodeTimeoutOutOfRangeRejected() {
        assertThat(validator().validate(props(true, "kb:rag:cache:invalidate:broadcast", 4, 5L)).valid())
                .isFalse();
        assertThat(validator().validate(props(true, "kb:rag:cache:invalidate:broadcast", 4, 5001L)).valid())
                .isFalse();
    }

    @Test
    @DisplayName("TC-PS6 空通道名被拒绝，总开关关闭时跳过子项校验")
    void emptyChannelRejectedButDisabledSkipsSubChecks() {
        assertThat(validator().validate(props(true, "  ", 4, 200L)).describe())
                .contains("channelName 不能为空");
        assertThat(validator().validate(props(false, "  ", 0, 5L)).valid()).isTrue();
    }

    @Test
    @DisplayName("TC-PS7 合法热刷新生效且视图字段齐全")
    void validHotRefreshApplied() {
        MockEnvironment environment = environment(false, true, 4, 200L);
        RagCachePubSubConfigService service = new RagCachePubSubConfigService(environment, validator());
        assertThat(service.current().enable()).isFalse();

        environment.setProperty("kb.rag.cache-pubsub.enable", "true");
        environment.setProperty("kb.rag.cache-pubsub.max-listener-thread", "8");
        assertThat(service.reloadFromEnvironment("test")).isTrue();
        assertThat(service.current().enable()).isTrue();
        assertThat(service.current().maxListenerThread()).isEqualTo(8);
        assertThat(service.view()).containsEntry("refreshSuccessCount", 1L);
        assertThat(service.view()).containsKeys("prefix", "enable", "channelName", "localIgnoreSelf",
                "maxListenerThread", "messageDecodeTimeoutMs", "loadedAt", "refreshSuccessCount",
                "refreshFailCount", "lastRefreshResult", "lastRefreshTime");
    }

    @Test
    @DisplayName("TC-PS8 非法热刷新保留旧快照并计数失败")
    void invalidHotRefreshKeepsPrevious() {
        MockEnvironment environment = environment(true, true, 6, 300L);
        RagCachePubSubConfigService service = new RagCachePubSubConfigService(environment, validator());
        assertThat(service.current().maxListenerThread()).isEqualTo(6);

        environment.setProperty("kb.rag.cache-pubsub.max-listener-thread", "99");
        assertThat(service.reloadFromEnvironment("test")).isFalse();
        assertThat(service.current().maxListenerThread()).isEqualTo(6);
        assertThat(service.view()).containsEntry("refreshFailCount", 1L);
        assertThat(service.view()).containsEntry("lastRefreshResult", "fail");
    }
}
