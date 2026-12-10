package com.enterprise.kb.common.actuator;

import com.enterprise.kb.testkit.RepoPaths;

import com.enterprise.kb.testkit.UnitTestBase;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【E-07】Actuator 端点暴露策略与访问矩阵（单元测试）。
 *
 * <p>覆盖三层：①{yaml} 里各 profile 的 {@code management.endpoints.web.exposure.include}
 * 是否符合"base 最小、dev/isolated/docker 全开、prod 最小 + 明细关闭"；
 * ②{@link ActuatorProperties} 的非法值收敛（access-mode 拼错必须收紧为 TOKEN）；
 * ③IP 白名单判定（空名单只放行回环、前缀通配、IPv4-mapped 归一化）。</p>
 *
 * <p>解析的是<b>真实</b> profile 文件而不是 mock，因此能挡住"改了逻辑忘了改 yml"这类漂移
 * （E-06 的 {@code ProfileHealthCheckConsistencyTest} 同一思路）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("E-07 Actuator 端点暴露与访问矩阵")
class ActuatorEndpointConfigTest extends UnitTestBase {

    /** profile 文件所在目录（surefire 的工作目录是 backend/） */
    private static final Path RESOURCE_DIR = RepoPaths.resourcesDir();

    @Test
    @DisplayName("TC-AE01 基础 profile 只暴露 health/info/prometheus 三件套")
    void baseProfileExposesMinimalSet() throws IOException {
        Map<String, Object> yaml = load("application.yml");
        String include = include(yaml);
        assertThat(include).as("base include").isEqualTo("health,info,prometheus");
        assertThat(include).doesNotContain("env-precheck", "rag", "cache", "redis");
        assertThat(showDetails(yaml)).as("base 不暴露依赖明细").isEqualTo("never");
    }

    @Test
    @DisplayName("TC-AE02 dev/isolated/docker 均放开 env-precheck 且暴露健康明细")
    void opsProfilesExposeEnvPrecheck() throws IOException {
        for (String profile : List.of("application-dev.yml", "application-isolated.yml", "application-docker.yml")) {
            Map<String, Object> yaml = load(profile);
            String include = include(yaml);
            assertThat(include).as(profile + " include").contains("health", "prometheus", "env-precheck");
            assertThat(include).as(profile + " 运维端点").contains("rag", "cache", "redis");
            assertThat(showDetails(yaml)).as(profile + " 明细").isEqualTo("always");
        }
    }

    @Test
    @DisplayName("TC-AE03 prod 暴露面最小、明细关闭、访问模式最严")
    void prodProfileIsStrictest() throws IOException {
        Map<String, Object> yaml = load("application-prod.yml");
        assertThat(include(yaml)).as("prod include")
                .isEqualTo("health,info,prometheus,env-precheck")
                .doesNotContain("rag", "cache", "redis");
        assertThat(showDetails(yaml)).isEqualTo("never");
        Map<String, Object> actuator = actuatorBlock(yaml);
        assertThat(actuator.get("access-mode")).isEqualTo("TOKEN_AND_IP");
        assertThat(actuator.get("runtime-health-enabled")).isEqualTo(true);
    }

    @Test
    @DisplayName("TC-AE04 base 与 dev 的访问模式默认值符合环境定位")
    void baseAndDevAccessModes() throws IOException {
        assertThat(actuatorBlock(load("application.yml")).get("access-mode"))
                .as("base 默认收紧").isEqualTo("TOKEN");
        assertThat(actuatorBlock(load("application-dev.yml")).get("access-mode"))
                .as("dev 本机免鉴权").isEqualTo("OPEN");
        assertThat(actuatorBlock(load("application-docker.yml")).get("access-mode"))
                .as("容器内要求令牌").isEqualTo("TOKEN");
    }

    @Test
    @DisplayName("TC-AE05 非法 access-mode 一律收紧为 TOKEN")
    void illegalAccessModeFallsBackToToken() {
        ActuatorProperties props = new ActuatorProperties();

        props.setAccessMode("open-ish");
        assertThat(props.effectiveMode()).isEqualTo(ActuatorProperties.MODE_TOKEN);
        assertThat(props.open()).isFalse();

        props.setAccessMode(null);
        assertThat(props.effectiveMode()).isEqualTo(ActuatorProperties.MODE_TOKEN);

        props.setAccessMode(" token_and_ip ");
        assertThat(props.effectiveMode()).isEqualTo(ActuatorProperties.MODE_TOKEN_AND_IP);
        assertThat(props.requireIpWhitelist()).isTrue();

        props.setAccessMode("OPEN");
        assertThat(props.open()).isTrue();
        assertThat(props.requireIpWhitelist()).isFalse();
    }

    @Test
    @DisplayName("TC-AE06 高危端点黑名单命中且大小写不敏感，业务端点不受影响")
    void blockedEndpointsCoverHighRiskOnes() {
        ActuatorProperties props = new ActuatorProperties();
        assertThat(props.blocked("shutdown")).isTrue();
        assertThat(props.blocked("ENV")).isTrue();
        assertThat(props.blocked("heapdump")).isTrue();
        assertThat(props.blocked("env-precheck")).as("自定义端点不在黑名单").isFalse();
        assertThat(props.blocked("rag")).as("业务端点不在黑名单").isFalse();
        assertThat(props.blocked("")).as("根路径不拦").isFalse();
        assertThat(props.blocked(null)).isFalse();

        props.setBlockedEndpoints(List.of("  Shutdown  "));
        assertThat(props.blocked("shutdown")).isTrue();
        assertThat(props.blocked("env")).as("白名单被覆盖后 env 不再拦截").isFalse();
    }

    @Test
    @DisplayName("TC-AE07 IP 白名单为空时只放行回环地址")
    void emptyWhitelistAllowsLoopbackOnly() {
        ActuatorProperties props = new ActuatorProperties();
        assertThat(props.ipAllowed("127.0.0.1")).isTrue();
        assertThat(props.ipAllowed("::1")).isTrue();
        assertThat(props.ipAllowed("0:0:0:0:0:0:0:1")).isTrue();
        assertThat(props.ipAllowed("::ffff:127.0.0.1")).as("IPv4-mapped 归一化").isTrue();
        assertThat(props.ipAllowed("10.1.2.3")).as("非回环且白名单为空").isFalse();
        assertThat(props.ipAllowed("")).isFalse();
        assertThat(props.ipAllowed(null)).isFalse();
    }

    @Test
    @DisplayName("TC-AE08 白名单支持的三种写法：精确、前缀、通配")
    void whitelistPatternForms() {
        ActuatorProperties props = new ActuatorProperties();
        props.setIpWhitelist(List.of("10.20.30.40", "192.168.", "172.16.*"));

        assertThat(props.ipAllowed("10.20.30.40")).isTrue();
        assertThat(props.ipAllowed("192.168.5.9")).as("点号前缀").isTrue();
        assertThat(props.ipAllowed("172.16.99.1")).as("星号通配").isTrue();
        assertThat(props.ipAllowed("10.20.30.41")).as("精确不匹配").isFalse();
        assertThat(props.ipAllowed("172.17.1.1")).isFalse();
        assertThat(props.ipAllowed("203.0.113.9")).isFalse();
    }

    @Test
    @DisplayName("TC-AE09 运行时探测缓存窗口收敛到 [1s, 10min]")
    void runtimeCacheWindowIsClamped() {
        ActuatorProperties props = new ActuatorProperties();
        assertThat(props.safeRuntimeHealthCacheMs()).isEqualTo(30_000L);
        props.setRuntimeHealthCacheMs(0);
        assertThat(props.safeRuntimeHealthCacheMs()).as("非法值回落默认").isEqualTo(30_000L);
        props.setRuntimeHealthCacheMs(500);
        assertThat(props.safeRuntimeHealthCacheMs()).isEqualTo(30_000L);
        props.setRuntimeHealthCacheMs(5_000);
        assertThat(props.safeRuntimeHealthCacheMs()).isEqualTo(5_000L);
        props.setRuntimeHealthCacheMs(9_999_999);
        assertThat(props.safeRuntimeHealthCacheMs()).isEqualTo(600_000L);
    }

    @Test
    @DisplayName("TC-AE10 运维视图字段齐全且不含敏感信息")
    void viewContainsOperationalFields() {
        ActuatorProperties props = new ActuatorProperties();
        props.setIpWhitelist(List.of("10.0.0.1"));
        Map<String, Object> view = props.view();
        assertThat(view).containsKeys("enabled", "accessMode", "ipWhitelist", "customEndpointsEnabled",
                "runtimeHealthEnabled", "runtimeHealthCacheMs", "blockedEndpoints");
        assertThat(view.get("accessMode")).isEqualTo("TOKEN");
        assertThat(view.get("ipWhitelist")).isEqualTo(List.of("10.0.0.1"));
        assertThat(String.valueOf(view)).doesNotContain("password", "secret", "token");
    }

    /**
     * 读取 profile 文件。
     *
     * @param fileName 文件名
     * @return 解析结果
     * @throws IOException 读取失败
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> load(String fileName) throws IOException {
        try (InputStream in = Files.newInputStream(RESOURCE_DIR.resolve(fileName))) {
            Object loaded = new Yaml().load(in);
            assertThat(loaded).as(fileName + " 必须是有效 YAML").isInstanceOf(Map.class);
            return (Map<String, Object>) loaded;
        }
    }

    /**
     * 取 {@code management.endpoints.web.exposure.include}。
     *
     * @param yaml root
     * @return 逗号分隔清单
     */
    @SuppressWarnings("unchecked")
    private String include(Map<String, Object> yaml) {
        Map<String, Object> management = (Map<String, Object>) yaml.get("management");
        assertThat(management).as("management 块缺失").isNotNull();
        Map<String, Object> endpoints = (Map<String, Object>) management.get("endpoints");
        Map<String, Object> web = (Map<String, Object>) endpoints.get("web");
        Map<String, Object> exposure = (Map<String, Object>) web.get("exposure");
        return String.valueOf(exposure.get("include"));
    }

    /**
     * 取 {@code management.endpoint.health.show-details}。
     *
     * @param yaml root
     * @return 取值
     */
    @SuppressWarnings("unchecked")
    private String showDetails(Map<String, Object> yaml) {
        Map<String, Object> management = (Map<String, Object>) yaml.get("management");
        Map<String, Object> endpoint = (Map<String, Object>) management.get("endpoint");
        Map<String, Object> health = (Map<String, Object>) endpoint.get("health");
        return String.valueOf(health.get("show-details"));
    }

    /**
     * 取 {@code app.actuator} 块。
     *
     * @param yaml root
     * @return 配置块
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> actuatorBlock(Map<String, Object> yaml) {
        Map<String, Object> app = (Map<String, Object>) yaml.get("app");
        assertThat(app).as("app 块缺失").isNotNull();
        Map<String, Object> actuator = (Map<String, Object>) app.get("actuator");
        assertThat(actuator).as("app.actuator 块缺失").isNotNull();
        return actuator;
    }
}
