package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import jakarta.validation.Validation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-33】集群广播预热配置层单测。
 *
 * <p>覆盖：默认值、Environment 绑定、JSR380 上下限、通道名校验、总开关关闭跳子项、
 * 合法热刷新、非法热刷新保留旧快照。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-33 集群预热配置")
@org.junit.jupiter.api.Tag("unit")
class RagCacheWarmupClusterConfigTest {

    private RagCacheWarmupClusterValidator validator;

    @BeforeEach
    void setUp() {
        validator = new RagCacheWarmupClusterValidator(Validation.buildDefaultValidatorFactory().getValidator());
    }

    private RagCacheWarmupClusterConfigService service(MockEnvironment env) {
        return new RagCacheWarmupClusterConfigService(env, validator);
    }

    private RagCacheWarmupClusterProperties props(boolean enable, String channel,
                                                 int expireSec, int dispatch, boolean self) {
        RagCacheWarmupClusterProperties p = new RagCacheWarmupClusterProperties();
        p.setEnable(enable);
        p.setChannelName(channel);
        p.setMsgExpireSec(expireSec);
        p.setMaxConcurrentDispatch(dispatch);
        p.setAllowSelfExecute(self);
        return p;
    }

    @Test
    @DisplayName("TC-C33-1 默认关闭，通道/有效期/并发/本机执行均为缺省值")
    void defaultsAreValidAndDisabled() {
        RagCacheWarmupClusterConfigService svc = service(new MockEnvironment());
        RagCacheWarmupClusterConfig config = svc.current();
        assertThat(config.enabled()).isFalse();
        assertThat(config.channelName()).isEqualTo("rag:cache:warmup:cluster:cmd");
        assertThat(config.msgExpireSec()).isEqualTo(60);
        assertThat(config.maxConcurrentDispatch()).isEqualTo(2);
        assertThat(config.allowSelfExecute()).isTrue();
        assertThat(svc.enabled()).isFalse();
    }

    @Test
    @DisplayName("TC-C33-2 启动从 Environment 绑定（含自定义通道与开关）")
    void loadsFromEnvironment() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("kb.rag.cache-warmup-cluster.enable", "true")
                .withProperty("kb.rag.cache-warmup-cluster.channel-name", "my:cluster:cmd")
                .withProperty("kb.rag.cache-warmup-cluster.msg-expire-sec", "120")
                .withProperty("kb.rag.cache-warmup-cluster.max-concurrent-dispatch", "4")
                .withProperty("kb.rag.cache-warmup-cluster.allow-self-execute", "false");
        RagCacheWarmupClusterConfig config = service(env).current();
        assertThat(config.enabled()).isTrue();
        assertThat(config.channelName()).isEqualTo("my:cluster:cmd");
        assertThat(config.msgExpireSec()).isEqualTo(120);
        assertThat(config.maxConcurrentDispatch()).isEqualTo(4);
        assertThat(config.allowSelfExecute()).isFalse();
    }

    @Test
    @DisplayName("TC-C33-3 并发上限 0 / 9 越界被拒绝")
    void rejectsOutOfRangeDispatch() {
        assertThat(validator.validate(props(true, "c", 60, 0, true)).valid()).isFalse();
        RagCacheWarmupClusterValidator.Result result = validator.validate(props(true, "c", 60, 9, true));
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("maxConcurrentDispatch");
    }

    @Test
    @DisplayName("TC-C33-4 指令有效期 4 / 3601 越界被拒绝")
    void rejectsOutOfRangeExpire() {
        assertThat(validator.validate(props(true, "c", 4, 2, true)).valid()).isFalse();
        RagCacheWarmupClusterValidator.Result result = validator.validate(props(true, "c", 3601, 2, true));
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("msgExpireSec");
    }

    @Test
    @DisplayName("TC-C33-5 空通道名被拒绝（启用态）")
    void rejectsBlankChannel() {
        RagCacheWarmupClusterValidator.Result result = validator.validate(props(true, "   ", 60, 2, true));
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("channelName");
    }

    @Test
    @DisplayName("TC-C33-6 总开关关闭时子项非法也放行")
    void disabledSkipsChildValidation() {
        RagCacheWarmupClusterValidator.Result result = validator.validate(props(false, "", 1, 99, true));
        assertThat(result.valid()).isTrue();
        assertThat(result.violations()).isEmpty();
    }

    @Test
    @DisplayName("TC-C33-7 合法热刷新生效且计数 +1")
    void validHotRefreshApplied() {
        RagCacheWarmupClusterConfigService svc = service(new MockEnvironment());
        boolean applied = svc.reload(props(true, "hot:cmd", 300, 5, false), "test");
        assertThat(applied).isTrue();
        RagCacheWarmupClusterConfig config = svc.current();
        assertThat(config.enabled()).isTrue();
        assertThat(config.channelName()).isEqualTo("hot:cmd");
        assertThat(config.msgExpireSec()).isEqualTo(300);
        assertThat(config.maxConcurrentDispatch()).isEqualTo(5);
        assertThat(config.allowSelfExecute()).isFalse();
        assertThat(svc.view()).containsEntry("refreshSuccessCount", 1L);
    }

    @Test
    @DisplayName("TC-C33-8 非法热刷新被拒绝，保留旧快照")
    void invalidHotRefreshKeepsPrevious() {
        RagCacheWarmupClusterConfigService svc = service(new MockEnvironment());
        svc.reload(props(true, "good:cmd", 200, 3, true), "seed");
        boolean applied = svc.reload(props(true, "bad:cmd", 99999, 3, true), "test");
        assertThat(applied).isFalse();
        RagCacheWarmupClusterConfig config = svc.current();
        assertThat(config.channelName()).isEqualTo("good:cmd");
        assertThat(config.msgExpireSec()).isEqualTo(200);
        assertThat(svc.view()).containsEntry("refreshFailCount", 1L);
        assertThat(svc.view()).containsEntry("lastRefreshResult", "fail");
    }

    @Test
    @DisplayName("TC-C33-9 view 视图字段齐全")
    void viewContainsAllFields() {
        RagCacheWarmupClusterConfigService svc = service(new MockEnvironment());
        assertThat(svc.view()).containsKeys("prefix", "config", "refreshSuccessCount",
                "refreshFailCount", "lastRefreshResult", "lastRefreshTime", "status");
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> configView = (java.util.Map<String, Object>) svc.view().get("config");
        assertThat(configView).containsKeys("enable", "channelName", "msgExpireSec",
                "maxConcurrentDispatch", "allowSelfExecute", "loadedAt");
    }

    @Test
    @DisplayName("TC-C33-10 配置指纹只跟随通道与并发上限变化")
    void poolFingerprintTracksChannelAndDispatch() {
        RagCacheWarmupClusterConfigService svc = service(new MockEnvironment());
        RagCacheWarmupClusterConfig base = svc.current();
        String fingerprint = base.poolFingerprint();
        assertThat(fingerprint).isEqualTo(base.channelName() + "/" + base.maxConcurrentDispatch());
        RagCacheWarmupClusterConfig changed = RagCacheWarmupClusterConfig.from(props(true, "x:cmd", 60, 3, true));
        assertThat(changed.poolFingerprint()).isNotEqualTo(fingerprint);
        assertThat(changed.sameAs(base)).isFalse();
    }
}
