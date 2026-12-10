package com.enterprise.kb.common.baserate;

import com.enterprise.kb.testkit.RepoPaths;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.mock.env.MockEnvironment;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【E-09】底座限流配置测试：绑定、默认值、非法值回落、路径分组、profile 真实性。
 *
 * <p>守的核心不变量：<b>默认全关</b>。只要默认 yml 里任何一个分组意外变成开启，
 * 存量接口就会开始返回 429，这是本任务最不可接受的回归。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("E-09 底座限流配置")
class BaseRateLimitConfigTest {

    @Test
    @DisplayName("TC-BR01 默认构造：总开关关闭 + 三组默认阈值与维度")
    void defaultsAreSafeAndDocumented() {
        BaseRateLimitProperties properties = new BaseRateLimitProperties();

        assertThat(properties.isEnabled()).isFalse();
        assertThat(properties.groupEnabled(RateLimitGroup.BUSINESS)).isFalse();
        assertThat(properties.groupEnabled(RateLimitGroup.OPERATE)).isFalse();
        assertThat(properties.groupEnabled(RateLimitGroup.INTERNAL_CALLBACK)).isFalse();

        assertThat(properties.safePermitsPerSecond(RateLimitGroup.BUSINESS)).isEqualTo(20);
        assertThat(properties.safeBurstCapacity(RateLimitGroup.BUSINESS)).isEqualTo(5);
        assertThat(properties.dimension(RateLimitGroup.BUSINESS)).isEqualTo(RateLimitDimension.USER_ID);

        assertThat(properties.safePermitsPerSecond(RateLimitGroup.OPERATE)).isEqualTo(5);
        assertThat(properties.safeBurstCapacity(RateLimitGroup.OPERATE)).isEqualTo(2);
        assertThat(properties.dimension(RateLimitGroup.OPERATE)).isEqualTo(RateLimitDimension.IP);

        assertThat(properties.safePermitsPerSecond(RateLimitGroup.INTERNAL_CALLBACK)).isEqualTo(50);
        assertThat(properties.safeBurstCapacity(RateLimitGroup.INTERNAL_CALLBACK)).isEqualTo(10);
        assertThat(properties.dimension(RateLimitGroup.INTERNAL_CALLBACK)).isEqualTo(RateLimitDimension.IP);
    }

    @Test
    @DisplayName("TC-BR02 绑定：分组 key 大小写不敏感，未声明的分组回落默认值")
    void bindsGroupKeysCaseInsensitively() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("app.base.rate-limit.enabled", "true")
                .withProperty("app.base.rate-limit.groups.operate.enabled", "true")
                .withProperty("app.base.rate-limit.groups.operate.permits-per-second", "3")
                .withProperty("app.base.rate-limit.groups.operate.burst-capacity", "7")
                .withProperty("app.base.rate-limit.groups.operate.dimension", "USER_ID");

        BaseRateLimitProperties properties = bind(environment);

        assertThat(properties.isEnabled()).isTrue();
        assertThat(properties.groupEnabled(RateLimitGroup.OPERATE)).isTrue();
        // 业务分组没有出现在配置里 → 默认关闭
        assertThat(properties.groupEnabled(RateLimitGroup.BUSINESS)).isFalse();
        assertThat(properties.safePermitsPerSecond(RateLimitGroup.OPERATE)).isEqualTo(3);
        assertThat(properties.safeBurstCapacity(RateLimitGroup.OPERATE)).isEqualTo(7);
        assertThat(properties.dimension(RateLimitGroup.OPERATE)).isEqualTo(RateLimitDimension.USER_ID);
    }

    @Test
    @DisplayName("TC-BR03 非法阈值回落该分组默认值（不是 clamp 到边界）")
    void invalidThresholdsFallBackToGroupDefaults() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("app.base.rate-limit.enabled", "true")
                .withProperty("app.base.rate-limit.groups.BUSINESS.enabled", "true")
                .withProperty("app.base.rate-limit.groups.BUSINESS.permits-per-second", "0")
                .withProperty("app.base.rate-limit.groups.BUSINESS.burst-capacity", "99999")
                .withProperty("app.base.rate-limit.groups.OPERATE.enabled", "true")
                .withProperty("app.base.rate-limit.groups.OPERATE.permits-per-second", "-5")
                .withProperty("app.base.rate-limit.groups.OPERATE.burst-capacity", "0");

        BaseRateLimitProperties properties = bind(environment);

        // 0 与 99999 都越界 → 落回 BUSINESS 默认 20 / 5
        assertThat(properties.safePermitsPerSecond(RateLimitGroup.BUSINESS)).isEqualTo(20);
        assertThat(properties.safeBurstCapacity(RateLimitGroup.BUSINESS)).isEqualTo(5);
        // 负数 / 0 → 落回 OPERATE 默认 5 / 2
        assertThat(properties.safePermitsPerSecond(RateLimitGroup.OPERATE)).isEqualTo(5);
        assertThat(properties.safeBurstCapacity(RateLimitGroup.OPERATE)).isEqualTo(2);
    }

    @Test
    @DisplayName("TC-BR04 路径分组：actuator → OPERATE，/api/internal → 内部回调，其余 → 业务")
    void classifiesPathsIntoGroups() {
        BaseRateLimitProperties properties = new BaseRateLimitProperties();

        assertThat(properties.groupOf("/actuator/health")).isEqualTo(RateLimitGroup.OPERATE);
        assertThat(properties.groupOf("/actuator/env-precheck")).isEqualTo(RateLimitGroup.OPERATE);
        assertThat(properties.groupOf("/api/internal/callback/kb")).isEqualTo(RateLimitGroup.INTERNAL_CALLBACK);
        assertThat(properties.groupOf("/api/rag/query")).isEqualTo(RateLimitGroup.BUSINESS);
        assertThat(properties.groupOf("/api/rag/query-export")).isEqualTo(RateLimitGroup.BUSINESS);
        assertThat(properties.groupOf(null)).isEqualTo(RateLimitGroup.BUSINESS);
        assertThat(properties.groupOf("")).isEqualTo(RateLimitGroup.BUSINESS);
    }

    @Test
    @DisplayName("TC-BR05 路径前缀可配置：改前缀后分组随之变化")
    void supportsCustomPathPrefix() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("app.base.rate-limit.path-prefix.operate", "/ops/")
                .withProperty("app.base.rate-limit.path-prefix.internal-callback", "/inner/");

        BaseRateLimitProperties properties = bind(environment);

        assertThat(properties.groupOf("/ops/metrics")).isEqualTo(RateLimitGroup.OPERATE);
        assertThat(properties.groupOf("/inner/hook")).isEqualTo(RateLimitGroup.INTERNAL_CALLBACK);
        // 老前缀不再匹配运维分组
        assertThat(properties.groupOf("/actuator/metrics")).isEqualTo(RateLimitGroup.BUSINESS);
    }

    @Test
    @DisplayName("TC-BR06 总开关关闭时，分组即使开启也一律放行（groupEnabled 双重与）")
    void masterSwitchGatesEveryGroup() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("app.base.rate-limit.enabled", "false")
                .withProperty("app.base.rate-limit.groups.OPERATE.enabled", "true");

        BaseRateLimitProperties properties = bind(environment);

        assertThat(properties.groupEnabled(RateLimitGroup.OPERATE)).isFalse();
    }

    @Test
    @DisplayName("TC-BR07 真实 yml：base 默认全关，三个分组阈值与注释一致")
    void baseYmlKeepsEverythingDisabled() {
        Map<String, Object> rateLimit = section("application.yml", "enabled", "groups", "path-prefix");

        assertThat(rateLimit.get("enabled")).isEqualTo(false);
        Map<String, Object> groups = asMap(rateLimit.get("groups"));
        assertThat(groups.keySet()).containsExactly("BUSINESS", "OPERATE", "INTERNAL_CALLBACK");
        for (String name : groups.keySet()) {
            assertThat(asMap(groups.get(name)).get("enabled")).as("%s 默认必须关闭", name).isEqualTo(false);
        }
        assertThat(asMap(groups.get("BUSINESS")).get("permits-per-second")).isEqualTo(20);
        assertThat(asMap(groups.get("OPERATE")).get("burst-capacity")).isEqualTo(2);
        assertThat(asMap(groups.get("OPERATE")).get("dimension")).isEqualTo("IP");
        assertThat(asMap(groups.get("BUSINESS")).get("dimension")).isEqualTo("USER_ID");
        Map<String, Object> prefix = asMap(rateLimit.get("path-prefix"));
        assertThat(prefix.get("operate")).isEqualTo("/actuator/");
        assertThat(prefix.get("internal-callback")).isEqualTo("/api/internal/");
    }

    @Test
    @DisplayName("TC-BR08 真实 yml：prod / isolated 只留注释示例，不含生效的底座限流配置")
    void profileYmlOnlyCarriesCommentedSamples() {
        for (String fileName : new String[]{"application-prod.yml", "application-isolated.yml"}) {
            Map<String, Object> app = appSection(fileName);
            Object base = app == null ? null : app.get("base");
            Object rateLimit = base == null ? null : asMap(base).get("rate-limit");
            if (rateLimit != null) {
                assertThat(asMap(rateLimit).get("enabled"))
                        .as("%s 不允许默认打开底座限流", fileName).isEqualTo(false);
            }
        }
    }

    @Test
    @DisplayName("TC-BR09 view()：暴露三组与路径前缀，供运维排查")
    void viewExposesEffectiveConfig() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("app.base.rate-limit.enabled", "true")
                .withProperty("app.base.rate-limit.groups.OPERATE.enabled", "true");

        Map<String, Object> view = bind(environment).view();

        assertThat(view).containsKeys("enabled", "groups", "pathPrefix");
        Map<String, Object> groups = asMap(view.get("groups"));
        assertThat(groups.keySet()).containsExactly("BUSINESS", "OPERATE", "INTERNAL_CALLBACK");
        assertThat(asMap(groups.get("OPERATE")).get("enabled")).isEqualTo(true);
        assertThat(asMap(groups.get("BUSINESS")).get("enabled")).isEqualTo(false);
    }

    @Test
    @DisplayName("TC-BR10 @RateLimit 注解默认值：只写 group 时其余字段不覆盖全局配置")
    void annotationDefaultsDoNotOverride() throws Exception {
        RateLimit annotation = SampleController.class.getDeclaredMethod("limited").getAnnotation(RateLimit.class);
        RateLimit defaults = SampleController.class.getDeclaredMethod("limitedWithGroupOnly")
                .getAnnotation(RateLimit.class);

        assertThat(annotation).isNotNull();
        assertThat(annotation.group()).isEqualTo(RateLimitGroup.OPERATE);
        assertThat(annotation.permitsPerSecond()).isEqualTo(100);
        assertThat(annotation.burstCapacity()).isEqualTo(20);
        assertThat(annotation.dimension()).isEqualTo(RateLimitDimension.UNSPECIFIED);
        assertThat(annotation.overrideGroup()).isFalse();

        // 只写 group 时，阈值与维度留空 → 不覆盖全局分组配置
        assertThat(defaults).isNotNull();
        assertThat(defaults.permitsPerSecond()).isEqualTo(-1);
        assertThat(defaults.burstCapacity()).isEqualTo(-1);
        assertThat(defaults.dimension()).isEqualTo(RateLimitDimension.UNSPECIFIED);
    }

    /**
     * 仅供 TC-BR10 反射取注解，不会被注册成组件。
     */
    static class SampleController {

        @RateLimit(group = RateLimitGroup.OPERATE, permitsPerSecond = 100, burstCapacity = 20)
        void limited() {
            // 无实现：只用于读取注解元数据
        }

        @RateLimit(group = RateLimitGroup.OPERATE)
        void limitedWithGroupOnly() {
            // 只覆盖分组，阈值沿用全局配置
        }
    }

    private static BaseRateLimitProperties bind(MockEnvironment environment) {
        BaseRateLimitProperties properties = new BaseRateLimitProperties();
        return Binder.get(environment)
                .bind(BaseRateLimitProperties.PREFIX, Bindable.ofInstance(properties))
                .orElse(properties);
    }

    private static Map<String, Object> section(String fileName, String... keys) {
        Object node = appRateLimit(fileName);
        assertThat(node).as("%s 中必须有 app.base.rate-limit", fileName).isNotNull();
        Map<String, Object> map = asMap(node);
        assertThat(map.keySet()).contains(keys);
        return map;
    }

    private static Object appRateLimit(String fileName) {
        Map<String, Object> app = appSection(fileName);
        if (app == null) {
            return null;
        }
        Object base = app.get("base");
        return base == null ? null : asMap(base).get("rate-limit");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> appSection(String fileName) {
        Path path = RepoPaths.resourcesDir().resolve(fileName);
        try (InputStream inputStream = Files.newInputStream(path)) {
            Map<String, Object> root = new Yaml().load(inputStream);
            Object app = root.get("app");
            return app == null ? null : (Map<String, Object>) app;
        } catch (Exception ex) {
            throw new IllegalStateException("读取 " + fileName + " 失败", ex);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value == null ? Map.of() : (Map<String, Object>) value;
    }
}
