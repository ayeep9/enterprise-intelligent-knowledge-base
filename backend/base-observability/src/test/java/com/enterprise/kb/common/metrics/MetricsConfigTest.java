package com.enterprise.kb.common.metrics;

import com.enterprise.kb.testkit.RepoPaths;

import com.enterprise.kb.testkit.UnitTestBase;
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
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【E-11】指标规约配置测试。
 *
 * <p>重点不是"字段能绑上"，而是三条防爆炸的闸门口径：
 * 白名单默认拒绝、阈值越界回落 2000（不是夹到边界）、命名前缀缺省补 {@code app.}。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("E-11 指标规约配置")
class MetricsConfigTest extends UnitTestBase {

    @Test
    @DisplayName("TC-MC01 默认值：开启、app. 前缀、阈值 2000、双写开启、高风险降级开启")
    void defaults() {
        MetricsProperties properties = new MetricsProperties();
        assertThat(properties.isOn()).isTrue();
        assertThat(properties.exportDeprecated()).isTrue();
        assertThat(properties.safeNamingPrefix()).isEqualTo("app.");
        assertThat(properties.safeHighCardinalityThreshold()).isEqualTo(2000);
        assertThat(properties.isRedactHighRiskTags()).isTrue();
        assertThat(properties.isHighCardinalityCheckEnabled()).isTrue();
        assertThat(properties.whitelisted("field")).isTrue();
        assertThat(properties.whitelisted("profile")).isTrue();
    }

    @Test
    @DisplayName("TC-MC02 白名单大小写不敏感，未知键默认拒绝")
    void whitelistIsCaseInsensitiveAndDefaultDeny() {
        MetricsProperties properties = new MetricsProperties();
        assertThat(properties.whitelisted("PROFILE")).isTrue();
        assertThat(properties.whitelisted(" Outcome ")).isTrue();
        assertThat(properties.whitelisted("userId")).isFalse();
        assertThat(properties.whitelisted("ip")).isFalse();
        assertThat(properties.whitelisted("kbId")).isFalse();
        assertThat(properties.whitelisted("")).isFalse();
        assertThat(properties.whitelisted(null)).isFalse();
    }

    @Test
    @DisplayName("TC-MC03 白名单置空等于全部拒绝（默认拒绝语义）")
    void emptyWhitelistRejectsAll() {
        MetricsProperties properties = new MetricsProperties();
        properties.setTagWhitelist(List.of());
        assertThat(properties.whitelisted("profile")).isFalse();
        assertThat(properties.whitelisted("field")).isFalse();
    }

    @Test
    @DisplayName("TC-MC04 阈值越界回落默认 2000，而不是夹到边界")
    void thresholdFallsBackInsteadOfClamp() {
        MetricsProperties properties = new MetricsProperties();
        properties.setHighCardinalityThreshold(5);
        assertThat(properties.safeHighCardinalityThreshold()).isEqualTo(2000);
        properties.setHighCardinalityThreshold(0);
        assertThat(properties.safeHighCardinalityThreshold()).isEqualTo(2000);
        properties.setHighCardinalityThreshold(500_000);
        assertThat(properties.safeHighCardinalityThreshold()).isEqualTo(2000);
        properties.setHighCardinalityThreshold(150);
        assertThat(properties.safeHighCardinalityThreshold()).isEqualTo(150);
        properties.setHighCardinalityThreshold(10);
        assertThat(properties.safeHighCardinalityThreshold()).isEqualTo(10);
    }

    @Test
    @DisplayName("TC-MC05 命名前缀为空时回落 app.")
    void namingPrefixFallback() {
        MetricsProperties properties = new MetricsProperties();
        properties.setNamingPrefix("  ");
        assertThat(properties.safeNamingPrefix()).isEqualTo("app.");
        properties.setNamingPrefix("biz.");
        assertThat(properties.safeNamingPrefix()).isEqualTo("biz.");
    }

    @Test
    @DisplayName("TC-MC06 废弃指标开关随总开关联动")
    void deprecatedExportFollowsMasterSwitch() {
        MetricsProperties properties = new MetricsProperties();
        assertThat(properties.exportDeprecated()).isTrue();
        properties.setDeprecatedExportEnabled(false);
        assertThat(properties.exportDeprecated()).isFalse();
        properties.setDeprecatedExportEnabled(true);
        properties.setEnabled(false);
        assertThat(properties.isOn()).isFalse();
        assertThat(properties.exportDeprecated()).isFalse();
    }

    @Test
    @DisplayName("TC-MC07 view() 输出配置元信息（不含业务值）")
    void viewExposesConfig() {
        Map<String, Object> view = new MetricsProperties().view();
        assertThat(view).containsKeys("prefix", "enabled", "namingPrefix", "tagWhitelist",
                "highCardinalityCheckEnabled", "highCardinalityThreshold",
                "deprecatedExportEnabled", "redactHighRiskTags");
        assertThat(view.get("prefix")).isEqualTo("app.base.metrics");
        assertThat(view.get("highCardinalityThreshold")).isEqualTo(2000);
    }

    @Test
    @DisplayName("TC-MC08 Binder 绑定（含关闭与阈值覆盖）")
    void bindsFromEnvironment() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("app.base.metrics.enabled", "false")
                .withProperty("app.base.metrics.high-cardinality-threshold", "300")
                .withProperty("app.base.metrics.tag-whitelist[0]", "profile")
                .withProperty("app.base.metrics.tag-whitelist[1]", "field");
        MetricsProperties properties = Binder.get(environment)
                .bind(MetricsProperties.PREFIX, Bindable.of(MetricsProperties.class))
                .orElseGet(MetricsProperties::new);
        assertThat(properties.isOn()).isFalse();
        assertThat(properties.safeHighCardinalityThreshold()).isEqualTo(300);
        assertThat(properties.whitelisted("profile")).isTrue();
        assertThat(properties.whitelisted("field")).isTrue();
        assertThat(properties.whitelisted("status")).isFalse();
    }

    @Test
    @DisplayName("TC-MC09 真实 base yml：默认开启、阈值 2000、白名单含 field")
    void baseYamlCarriesDefaults() throws Exception {
        try (InputStream in = Files.newInputStream(RepoPaths.resourcesDir().resolve("application.yml"))) {
            Map<String, Object> root = new Yaml().load(in);
            Map<String, Object> metrics = section(root);
            assertThat(metrics.get("enabled")).isEqualTo(true);
            assertThat(metrics.get("naming-prefix")).isEqualTo("app.");
            assertThat(metrics.get("high-cardinality-threshold")).isEqualTo(2000);
            assertThat(metrics.get("deprecated-export-enabled")).isEqualTo(true);
            assertThat(((List<?>) metrics.get("tag-whitelist")).stream().map(String::valueOf).toList())
                    .contains("profile", "field", "group", "dimension");
        }
    }

    @Test
    @DisplayName("TC-MC10 prod / isolated 只提供注释态样例，不覆盖默认值")
    void profileSamplesAreCommentedOut() throws Exception {
        for (String file : new String[]{"application-prod.yml", "application-isolated.yml"}) {
            String text = Files.readString(RepoPaths.resourcesDir().resolve(file));
            assertThat(text).as(file).contains("【E-11】");
            Map<String, Object> root;
            try (InputStream in = Files.newInputStream(RepoPaths.resourcesDir().resolve(file))) {
                root = new Yaml().load(in);
            }
            Map<String, Object> app = root.get("app") instanceof Map<?, ?> map ? castMap(map) : Map.of();
            Map<String, Object> base = app.get("base") instanceof Map<?, ?> map ? castMap(map) : Map.of();
            assertThat(base).as(file + " 不应激活 metrics 配置").doesNotContainKey("metrics");
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> section(Map<String, Object> root) {
        Map<String, Object> app = castMap(root.get("app"));
        return castMap(app.get("base")).get("metrics") instanceof Map<?, ?> metrics
                ? castMap(metrics)
                : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }
}
