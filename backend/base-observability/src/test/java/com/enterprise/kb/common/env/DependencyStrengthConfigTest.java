package com.enterprise.kb.common.env;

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
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 【E-08】依赖强弱配置测试：宽松解析、默认矩阵、非法值回落、profile 矩阵、yaml 真实性。
 *
 * <p>这组用例守的是"E-08 默认无感"：默认 yml 的强弱矩阵必须与 E-06 上线行为逐字一致，
 * 且任何非法配置都不允许让应用启动失败。</p>
 */
@Tag("unit")
@DisplayName("E-08 依赖强弱配置")
class DependencyStrengthConfigTest {

    @Test
    @DisplayName("TC-DS01 宽松解析：合法布尔字面量全部识别")
    void parsesBooleanLiterals() {
        assertThat(DependencyStrengthRules.parseStrong("true")).isTrue();
        assertThat(DependencyStrengthRules.parseStrong("TRUE")).isTrue();
        assertThat(DependencyStrengthRules.parseStrong(" 1 ")).isTrue();
        assertThat(DependencyStrengthRules.parseStrong("yes")).isTrue();
        assertThat(DependencyStrengthRules.parseStrong("on")).isTrue();
        assertThat(DependencyStrengthRules.parseStrong("false")).isFalse();
        assertThat(DependencyStrengthRules.parseStrong("0")).isFalse();
        assertThat(DependencyStrengthRules.parseStrong("no")).isFalse();
        assertThat(DependencyStrengthRules.parseStrong("off")).isFalse();
        assertThat(DependencyStrengthRules.parseStrong(Boolean.TRUE)).isTrue();
        assertThat(DependencyStrengthRules.parseStrong(null)).isNull();
        assertThat(DependencyStrengthRules.parseStrong("maybe")).isNull();
        assertThat(DependencyStrengthRules.parseStrong("")).isNull();
    }

    @Test
    @DisplayName("TC-DS02 非法值/缺省值回落默认矩阵")
    void fallsBackToDefaultMatrix() {
        assertThat(DependencyStrengthRules.resolveStrong(null, true)).isTrue();
        assertThat(DependencyStrengthRules.resolveStrong("", false)).isFalse();
        assertThat(DependencyStrengthRules.resolveStrong("not-a-bool", true)).isTrue();
        assertThat(DependencyStrengthRules.resolveStrong("not-a-bool", false)).isFalse();
        assertThat(DependencyStrengthRules.resolveStrong("false", true)).isFalse();
    }

    @Test
    @DisplayName("TC-DS03 代码默认矩阵与 E-06 完全一致")
    void defaultMatrixMatchesE06() {
        EnvironmentHealthCheckProperties properties = new EnvironmentHealthCheckProperties();
        Map<String, Boolean> matrix = DependencyStrengthRules.matrix(properties.getComponents());
        assertThat(matrix).containsExactly(
                Map.entry("nacos", true),
                Map.entry("mysql", true),
                Map.entry("redis", false),
                Map.entry("milvus", false),
                Map.entry("minio", false));
        assertThat(DependencyStrengthRules.defaultStrong("nacos")).isTrue();
        assertThat(DependencyStrengthRules.defaultStrong("minio")).isFalse();
        assertThat(DependencyStrengthRules.defaultStrong("unknown")).isFalse();
    }

    @Test
    @DisplayName("TC-DS04 组件级覆盖：strong 配置优先于默认值")
    void componentOverrideWins() {
        EnvironmentHealthCheckProperties.Component redis = EnvironmentHealthCheckProperties.Component.of(true, false);
        assertThat(redis.isStrong()).isFalse();
        redis.setStrong("true");
        assertThat(redis.isStrong()).isTrue();
        assertThat(redis.rawStrong()).isEqualTo("true");

        EnvironmentHealthCheckProperties.Component mysql = EnvironmentHealthCheckProperties.Component.of(true, true);
        mysql.setStrong("no");
        assertThat(mysql.isStrong()).isFalse();
    }

    @Test
    @DisplayName("TC-DS05 启动绑定：非法 strong 值不会让绑定失败")
    void invalidStrongDoesNotBreakBinding() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("app.env.health-check.enabled", "true")
                .withProperty("app.env.health-check.components.nacos.strong", "yes!")
                .withProperty("app.env.health-check.components.redis.strong", "definitely");
        EnvironmentHealthCheckProperties properties = new EnvironmentHealthCheckProperties();
        assertThatCode(() -> Binder.get(environment)
                .bind("app.env.health-check", Bindable.ofInstance(properties)))
                .doesNotThrowAnyException();
        assertThat(properties.getComponents().getNacos().isStrong())
                .as("非法值回落默认：nacos 仍是强依赖")
                .isTrue();
        assertThat(properties.getComponents().getRedis().isStrong())
                .as("非法值回落默认：redis 仍是弱依赖")
                .isFalse();
    }

    @Test
    @DisplayName("TC-DS06 启动绑定：合法配置按 profile 生效")
    void validConfigBinds() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("app.env.health-check.components.redis.strong", "true")
                .withProperty("app.env.health-check.components.mysql.strong", "false");
        EnvironmentHealthCheckProperties properties = new EnvironmentHealthCheckProperties();
        Binder.get(environment).bind("app.env.health-check", Bindable.ofInstance(properties));
        assertThat(properties.getComponents().getRedis().isStrong()).isTrue();
        assertThat(properties.getComponents().getMysql().isStrong()).isFalse();
        assertThat(properties.getComponents().getNacos().isStrong()).isTrue();
    }

    @Test
    @DisplayName("TC-DS07 校验：非法布尔值与未知组件名被识别（不抛异常）")
    void detectsViolations() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("app.env.health-check.components.redis.strong", "maybe")
                .withProperty("app.env.health-check.components.oracle.enabled", "true")
                .withProperty("app.env.health-check.components.mysql.strong", "true");
        List<String> violations = DependencyStrengthRules.violations(environment);
        assertThat(violations).anySatisfy(v -> assertThat(v).contains("redis").contains("maybe"));
        assertThat(violations).anySatisfy(v -> assertThat(v).contains("oracle"));
        assertThat(violations).noneSatisfy(v -> assertThat(v).startsWith("组件 mysql"));
    }

    @Test
    @DisplayName("TC-DS08 校验：合法配置零违规")
    void cleanConfigHasNoViolation() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("app.env.health-check.components.nacos.strong", "true")
                .withProperty("app.env.health-check.components.redis.strong", "off")
                .withProperty("app.env.health-check.rate-limit.enabled", "true");
        assertThat(DependencyStrengthRules.violations(environment)).isEmpty();
    }

    @Test
    @DisplayName("TC-DS09 默认 yml：强弱矩阵与限流默认值与 E-06/E-07 对齐")
    void baseYamlKeepsDefaultMatrix() {
        Map<String, Object> yaml = loadYaml("application.yml");
        Map<String, Object> healthCheck = healthCheckNode(yaml);
        assertThat(healthCheck.get("enabled")).isEqualTo(Boolean.FALSE);

        Map<String, Object> components = asMap(healthCheck.get("components"));
        assertThat(asMap(components.get("nacos")).get("strong")).isEqualTo(Boolean.TRUE);
        assertThat(asMap(components.get("mysql")).get("strong")).isEqualTo(Boolean.TRUE);
        assertThat(asMap(components.get("redis")).get("strong")).isEqualTo(Boolean.FALSE);
        assertThat(asMap(components.get("milvus")).get("strong")).isEqualTo(Boolean.FALSE);
        assertThat(asMap(components.get("minio")).get("strong")).isEqualTo(Boolean.FALSE);

        Map<String, Object> rateLimit = asMap(healthCheck.get("rate-limit"));
        assertThat(rateLimit.get("enabled")).isEqualTo(Boolean.TRUE);
        assertThat(rateLimit.get("permits-per-second")).isEqualTo(2);
        assertThat(rateLimit.get("window-burst")).isEqualTo(3);
    }

    @Test
    @DisplayName("TC-DS10 profile 矩阵：isolated 继承默认，prod 把 redis 提升为强依赖")
    void profileMatrices() {
        Map<String, Object> isolated = healthCheckNode(loadYaml("application-isolated.yml"));
        assertThat(isolated.get("enabled")).isEqualTo(Boolean.TRUE);
        assertThat(isolated.get("components"))
                .as("isolated 不覆盖强弱矩阵，继承 base 默认")
                .isNull();

        Map<String, Object> prodComponents = asMap(healthCheckNode(loadYaml("application-prod.yml")).get("components"));
        assertThat(asMap(prodComponents.get("redis")).get("strong"))
                .as("prod 的 redis 是 profile 级覆盖实例")
                .isEqualTo(Boolean.TRUE);
        assertThat(asMap(prodComponents.get("nacos")).get("strong")).isEqualTo(Boolean.TRUE);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> loadYaml(String fileName) {
        Path path = RepoPaths.resourcesDir().resolve(fileName);
        assertThat(Files.exists(path)).as("缺少配置文件 %s", fileName).isTrue();
        try (InputStream in = Files.newInputStream(path)) {
            return new Yaml().load(in);
        } catch (Exception ex) {
            throw new IllegalStateException("解析 yaml 失败：" + fileName, ex);
        }
    }

    private static Map<String, Object> healthCheckNode(Map<String, Object> yaml) {
        return asMap(asMap(asMap(yaml.get("app")).get("env")).get("health-check"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        assertThat(value).as("期望是 map 节点").isInstanceOf(Map.class);
        return (Map<String, Object>) value;
    }
}
