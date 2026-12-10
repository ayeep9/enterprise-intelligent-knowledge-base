package com.enterprise.kb.common.log;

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
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【E-10】结构化日志配置测试。
 *
 * <p>守两条底线：①默认关闭（关闭时存量日志必须逐字不变）；②脱敏规则非法只跳过、不影响启动。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("E-10 结构化日志配置")
class StructLogConfigTest {

    private static final Path RESOURCES = RepoPaths.resourcesDir();

    @Test
    @DisplayName("TC-SL01 默认构造：总开关与脱敏全关，白名单含链路字段")
    void defaultsAreOff() {
        StructLogProperties properties = new StructLogProperties();

        assertThat(properties.isOn()).isFalse();
        assertThat(properties.isMaskingOn()).isFalse();
        assertThat(properties.whitelisted("traceId")).isTrue();
        assertThat(properties.whitelisted("errorCode")).isTrue();
        assertThat(properties.whitelisted("message")).isFalse();
        // 规则为空时回落到内置六条
        assertThat(properties.effectiveRules()).hasSize(6);
    }

    @Test
    @DisplayName("TC-SL02 白名单为空时任何字段都要脱敏")
    void emptyWhitelistMasksEverything() {
        StructLogProperties properties = new StructLogProperties();
        properties.setMaskWhitelist(List.of());

        assertThat(properties.whitelisted("traceId")).isFalse();
        assertThat(properties.whitelisted(null)).isFalse();
    }

    @Test
    @DisplayName("TC-SL03 非法正则的规则被跳过（fail-open），合法规则仍生效")
    void invalidRegexIsSkipped() {
        StructLogProperties properties = new StructLogProperties();
        MaskRule broken = new MaskRule(null, "([a-z", "***");
        MaskRule fine = new MaskRule("mobile", "\\d{11}", "***");
        properties.setRules(List.of(broken, fine));

        assertThat(properties.effectiveRules()).containsExactly(fine);
        assertThat(broken.compiled()).isEmpty();
        assertThat(fine.compiled()).isPresent();
    }

    @Test
    @DisplayName("TC-SL04 停用的规则不参与生效列表")
    void disabledRuleIsIgnored() {
        MaskRule disabled = new MaskRule(null, "\\d+", "***");
        disabled.setEnabled(false);
        StructLogProperties properties = new StructLogProperties();
        properties.setRules(List.of(disabled));

        assertThat(properties.effectiveRules()).isEmpty();
        assertThat(disabled.compiled()).isEmpty();
    }

    @Test
    @DisplayName("TC-SL05 字段名匹配：空 fieldName 对所有字段生效，指定 fieldName 只匹配自身")
    void appliesToSemantics() {
        MaskRule any = new MaskRule(null, "x", "***");
        MaskRule named = new MaskRule("password", "x", "***");

        assertThat(any.appliesTo("anything")).isTrue();
        assertThat(named.appliesTo("password")).isTrue();
        assertThat(named.appliesTo("Password")).isTrue();
        assertThat(named.appliesTo("token")).isFalse();
    }

    @Test
    @DisplayName("TC-SL06 Binder 绑定：开关与白名单来自配置，规则留空回落内置")
    void bindsFromEnvironment() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("app.base.struct-log.enabled", "true")
                .withProperty("app.base.struct-log.mask-enabled", "true")
                .withProperty("app.base.struct-log.mask-whitelist[0]", "traceId")
                .withProperty("app.base.struct-log.mask-whitelist[1]", "errorCode");

        StructLogProperties properties = Binder.get(environment)
                .bind("app.base.struct-log", Bindable.of(StructLogProperties.class))
                .orElseGet(StructLogProperties::new);

        assertThat(properties.isOn()).isTrue();
        assertThat(properties.isMaskingOn()).isTrue();
        assertThat(properties.getMaskWhitelist()).containsExactly("traceId", "errorCode");
        assertThat(properties.effectiveRules()).hasSize(6);
    }

    @Test
    @DisplayName("TC-SL07 真实 application.yml：struct-log 默认关闭且 rules 为空")
    void baseYmlKeepsItOff() throws Exception {
        Map<String, Object> root = loadYaml("application.yml");
        Map<String, Object> structLog = at(root, "app", "base", "struct-log");

        assertThat(structLog).isNotNull();
        assertThat(structLog.get("enabled")).isEqualTo(false);
        assertThat(structLog.get("mask-enabled")).isEqualTo(false);
        assertThat((List<?>) structLog.get("rules")).isEmpty();
    }

    @Test
    @DisplayName("TC-SL08 isolated / prod 只在注释里给样例，不实际开启")
    void isolatedAndProdStayOff() throws Exception {
        for (String file : List.of("application-isolated.yml", "application-prod.yml")) {
            Map<String, Object> root = loadYaml(file);
            Map<String, Object> app = asMap(root.get("app"));
            Map<String, Object> base = app == null ? null : asMap(app.get("base"));
            Map<String, Object> structLog = base == null ? null : asMap(base.get("struct-log"));
            assertThat(structLog).as(file + " 不应实际配置 struct-log").isNull();
        }
    }

    @Test
    @DisplayName("TC-SL09 view() 只输出元信息：含规则条数与正则，不含任何业务样例值")
    void viewIsMetadataOnly() {
        StructLogProperties properties = new StructLogProperties();
        properties.setEnabled(true);
        properties.setMaskEnabled(true);

        Map<String, Object> view = properties.view();

        assertThat(view).containsKeys("enabled", "maskEnabled", "whitelist", "ruleCount", "rules");
        assertThat(view.get("ruleCount")).isEqualTo(6);
        assertThat(view.toString()).doesNotContain("13800138000").doesNotContain("secret-value");
    }

    @Test
    @DisplayName("TC-SL10 MaskRule.defaults() 六条规则均能编译")
    void defaultRulesCompile() {
        List<MaskRule> rules = MaskRule.defaults();

        assertThat(rules).hasSize(6);
        assertThat(rules).allSatisfy(rule -> assertThat(rule.compiled()).isPresent());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> loadYaml(String fileName) throws Exception {
        try (InputStream input = Files.newInputStream(RESOURCES.resolve(fileName))) {
            return new Yaml().load(input);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> at(Map<String, Object> root, String... path) {
        Object current = root;
        for (String key : path) {
            if (!(current instanceof Map<?, ?> map)) {
                return null;
            }
            current = map.get(key);
        }
        return asMap(current);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
    }
}
