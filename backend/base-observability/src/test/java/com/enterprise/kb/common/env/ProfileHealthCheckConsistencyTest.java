package com.enterprise.kb.common.env;

import com.enterprise.kb.testkit.RepoPaths;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【E-06】多 profile 与编排文件的一致性校验。
 *
 * <p>这组用例守的是"配置漂移"这类<b>不会编译报错、只会在部署时炸</b>的问题：
 * dev 忘了关预检、docker 忘了关 nacos 探测、prod 忘了 FAIL_FAST、compose 忘了传开关，
 * 任何一条发生都会让"本地能跑、容器起不来"。</p>
 *
 * <p>用 SnakeYAML 直接解析仓库里的真实文件（而不是断言 Java 常量），
 * 这样改 yml 的人一定会被这组用例拦下来。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("E-06 profile 与编排一致性")
class ProfileHealthCheckConsistencyTest {

    /** 资源目录（相对 backend 模块根） */
    private static final Path RESOURCES = RepoPaths.resourcesDir();

    /** 部署目录（相对仓库根） */
    private static final Path DEPLOY = RepoPaths.repoRoot().resolve("deploy");

    @Test
    @DisplayName("TC-PH01 base / dev / test 默认关闭预检，isolated / docker / prod 开启")
    void profileSwitchMatrix() {
        assertThat(healthCheck(base())).containsEntry("enabled", false);
        assertThat(healthCheck(profile("dev"))).containsEntry("enabled", false);
        assertThat(healthCheck(profile("test"))).containsEntry("enabled", false);
        assertThat(healthCheck(profile("isolated"))).containsEntry("enabled", true);
        assertThat(healthCheck(profile("docker"))).containsEntry("enabled", true);
        assertThat(healthCheck(profile("prod"))).containsEntry("enabled", true);
    }

    @Test
    @DisplayName("TC-PH02 prod 严格：FAIL_FAST 且五个组件全部标记为强依赖")
    @SuppressWarnings("unchecked")
    void prodIsStrict() {
        Map<String, Object> health = healthCheck(profile("prod"));
        assertThat(health).containsEntry("strategy", "FAIL_FAST");
        Map<String, Object> components = (Map<String, Object>) health.get("components");
        assertThat(components).containsOnlyKeys("nacos", "mysql", "redis", "milvus", "minio");
        for (String name : List.of("nacos", "mysql", "redis", "milvus", "minio")) {
            Map<String, Object> component = (Map<String, Object>) components.get(name);
            assertThat(component)
                    .as("prod 组件 %s 必须强依赖", name)
                    .containsEntry("strong", true)
                    .containsEntry("enabled", true);
        }
        assertThat(migration(profile("prod"))).containsEntry("enabled", false);
    }

    @Test
    @DisplayName("TC-PH03 docker 关闭 nacos 探测（基础编排无 Nacos 容器），isolated 保持开启")
    @SuppressWarnings("unchecked")
    void dockerDisablesNacosProbe() {
        Map<String, Object> dockerHealth = healthCheck(profile("docker"));
        Map<String, Object> dockerComponents = (Map<String, Object>) dockerHealth.get("components");
        Map<String, Object> dockerNacos = (Map<String, Object>) dockerComponents.get("nacos");
        assertThat(dockerNacos).containsEntry("enabled", false);

        Map<String, Object> isolatedHealth = healthCheck(profile("isolated"));
        Object isolatedComponents = isolatedHealth.get("components");
        assertThat(isolatedComponents).isNull();

        Map<String, Object> baseComponents = components(base());
        for (String name : List.of("nacos", "mysql", "redis", "milvus", "minio")) {
            assertThat(baseComponents).containsKey(name);
        }
    }

    @Test
    @DisplayName("TC-PH04 base 声明了强/弱依赖默认值（nacos+mysql 强，其余弱）")
    @SuppressWarnings("unchecked")
    void baseDeclaresStrongAndWeakDefaults() {
        Map<String, Object> components = components(base());
        assertThat((Map<String, Object>) components.get("nacos")).containsEntry("strong", true);
        assertThat((Map<String, Object>) components.get("mysql")).containsEntry("strong", true);
        assertThat((Map<String, Object>) components.get("redis")).containsEntry("strong", false);
        assertThat((Map<String, Object>) components.get("milvus")).containsEntry("strong", false);
        assertThat((Map<String, Object>) components.get("minio")).containsEntry("strong", false);
        assertThat(healthCheck(base())).containsEntry("connect-timeout-ms", 2000);
    }

    @Test
    @DisplayName("TC-PH05 compose：backend 注入 E-06 开关，且默认关闭 nacos 探测")
    @SuppressWarnings("unchecked")
    void composePassesHealthCheckSwitches() {
        Map<String, Object> compose = loadCompose("docker-compose.yml");
        Map<String, Object> services = (Map<String, Object>) compose.get("services");
        Map<String, Object> backend = (Map<String, Object>) services.get("backend");
        Map<String, Object> environment = (Map<String, Object>) backend.get("environment");

        assertThat(environment).containsKeys(
                "APP_ENV_HEALTHCHECK_ENABLED",
                "APP_ENV_HEALTHCHECK_STRATEGY",
                "APP_ENV_HEALTHCHECK_CONNECTTIMEOUTMS",
                "APP_ENV_HEALTHCHECK_RETRYCOUNT",
                "APP_ENV_HEALTHCHECK_COMPONENTS_NACOS_ENABLED");
        assertThat(String.valueOf(environment.get("APP_ENV_HEALTHCHECK_COMPONENTS_NACOS_ENABLED")))
                .contains("false");
        // 强依赖 mysql 必须先 healthy 才能启动 backend
        Map<String, Object> dependsOn = (Map<String, Object>) backend.get("depends_on");
        assertThat((Map<String, Object>) dependsOn.get("mysql")).containsEntry("condition", "service_healthy");
    }

    @Test
    @DisplayName("TC-PH06 nacos override：带 readiness 健康检查、backend 依赖其 service_healthy")
    @SuppressWarnings("unchecked")
    void nacosOverrideWiresHealthCheckAndDependency() {
        Path override = DEPLOY.resolve("docker-compose.nacos.yml");
        assertThat(Files.exists(override)).isTrue();
        Map<String, Object> compose = loadCompose("docker-compose.nacos.yml");
        Map<String, Object> services = (Map<String, Object>) compose.get("services");

        Map<String, Object> nacos = (Map<String, Object>) services.get("nacos");
        assertThat(nacos.get("profiles")).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.LIST)
                .contains("nacos");
        Map<String, Object> healthcheck = (Map<String, Object>) nacos.get("healthcheck");
        // Nacos 3.x 的 console 拆到 8080，8848 上探 readiness 会 404，改用命名服务 metrics
        assertThat(String.valueOf(healthcheck.get("test"))).contains("/nacos/v1/ns/operator/metrics");

        Map<String, Object> backend = (Map<String, Object>) services.get("backend");
        Map<String, Object> dependsOn = (Map<String, Object>) backend.get("depends_on");
        assertThat((Map<String, Object>) dependsOn.get("nacos")).containsEntry("condition", "service_healthy");
        Map<String, Object> environment = (Map<String, Object>) backend.get("environment");
        assertThat(String.valueOf(environment.get("APP_ENV_HEALTHCHECK_COMPONENTS_NACOS_ENABLED")))
                .isEqualTo("true");
    }

    @Test
    @DisplayName("TC-PH07 .env.example 提供 E-06 开关模板")
    void envExampleDocumentsSwitches() throws Exception {
        String env = Files.readString(DEPLOY.resolve(".env.example"));
        assertThat(env).contains("APP_ENV_HEALTHCHECK_ENABLED=true");
        assertThat(env).contains("APP_ENV_HEALTHCHECK_STRATEGY=SKIP");
        assertThat(env).contains("APP_ENV_HEALTHCHECK_COMPONENTS_NACOS_ENABLED=false");
        assertThat(env).contains("KB_RAG_NACOS_SERVER_ADDR=");
    }

    /**
     * 读取 base 配置。
     *
     * @return 根 Map
     */
    private Map<String, Object> base() {
        return yaml().load(resource("application.yml"));
    }

    /**
     * 读取 profile 配置。
     *
     * @param name profile 名
     * @return 根 Map
     */
    private Map<String, Object> profile(String name) {
        return yaml().load(resource("application-" + name + ".yml"));
    }

    /**
     * 打开资源文件流。
     *
     * @param fileName 文件名
     * @return 输入流
     */
    private InputStream resource(String fileName) {
        try {
            return Files.newInputStream(RESOURCES.resolve(fileName));
        } catch (Exception ex) {
            throw new IllegalStateException("读取配置失败：" + fileName, ex);
        }
    }

    /**
     * 取 app.env.health-check 节点。
     *
     * @param root 根 Map
     * @return health-check 节点
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> healthCheck(Map<String, Object> root) {
        Map<String, Object> app = (Map<String, Object>) root.get("app");
        assertThat(app).as("必须存在 app 节点").isNotNull();
        Map<String, Object> env = (Map<String, Object>) app.get("env");
        assertThat(env).as("必须存在 app.env 节点").isNotNull();
        Map<String, Object> health = (Map<String, Object>) env.get("health-check");
        assertThat(health).as("必须存在 app.env.health-check 节点").isNotNull();
        return health;
    }

    /**
     * 取 app.migration 节点。
     *
     * @param root 根 Map
     * @return migration 节点
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> migration(Map<String, Object> root) {
        Map<String, Object> app = (Map<String, Object>) root.get("app");
        return (Map<String, Object>) app.get("migration");
    }

    /**
     * 取 base 的 components 节点。
     *
     * @param root 根 Map
     * @return components 节点
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> components(Map<String, Object> root) {
        return (Map<String, Object>) healthCheck(root).get("components");
    }

    /**
     * 读取 deploy 目录下的编排文件。
     *
     * @param fileName 文件名
     * @return 根 Map
     */
    private Map<String, Object> loadCompose(String fileName) {
        try (InputStream in = Files.newInputStream(DEPLOY.resolve(fileName))) {
            return yaml().load(in);
        } catch (Exception ex) {
            throw new IllegalStateException("读取编排文件失败：" + fileName, ex);
        }
    }

    /**
     * 新建 YAML 解析器。
     *
     * @return 解析器
     */
    private Yaml yaml() {
        return new Yaml();
    }
}
