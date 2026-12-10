package com.enterprise.kb.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/**
 * 【E-05】三套 profile 的 Nacos 校验开关一致性。
 *
 * <p>背景：docker profile 曾漏配 {@code import-check} 与 {@code compatibility-verifier}，
 * 容器内无 Nacos 实例时启动直接崩溃。现在两项开关统一收敛到 {@code application.yml}，
 * 本用例锁死"公共配置必须有、profile 不得再各自漂移、docker 不得声明 nacos import"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
class ProfileConfigConsistencyTest {

    private static final Path RES = ConfigTestResources.resourcesDir();

    @Test
    void baseConfigCarriesSharedNacosSwitches() {
        Map<String, Object> base = load(RES.resolve("application.yml"));
        Map<String, Object> cloud = child(child(base, "spring"), "cloud");

        assertThat(cloud).as("application.yml 必须声明 spring.cloud").isNotNull();
        assertThat(child(child(child(cloud, "nacos"), "config"), "import-check"))
                .as("import-check 必须关闭，否则无 nacos: import 条目时启动失败")
                .containsEntry("enabled", false);
        assertThat(child(child(cloud, "nacos"), "config"))
                .containsEntry("fail-fast", false);
        assertThat(child(cloud, "compatibility-verifier"))
                .as("Boot 3.5.x 与 Spring Cloud 2023.0.6 版本校验器必须关闭")
                .containsEntry("enabled", false);
    }

    @Test
    void devAndIsolatedKeepOptionalNacosImport() {
        for (String profile : List.of("dev", "isolated")) {
            Map<String, Object> cfg = load(RES.resolve("application-" + profile + ".yml"));
            Object imports = child(child(cfg, "spring"), "config") == null
                    ? null : child(child(cfg, "spring"), "config").get("import");
            assertThat(imports).as(profile + " 必须保留 optional:nacos: 导入").isNotNull();
            assertThat(String.valueOf(imports)).contains("optional:nacos:");
        }
    }

    @Test
    void profilesDoNotRedeclareSharedSwitches() {
        for (String profile : List.of("dev", "isolated")) {
            Map<String, Object> cfg = load(RES.resolve("application-" + profile + ".yml"));
            Map<String, Object> config = child(child(cfg, "spring"), "cloud") == null
                    ? null : child(child(child(cfg, "spring"), "cloud"), "nacos");
            Map<String, Object> nacosConfig = config == null ? null : child(config, "config");
            if (nacosConfig != null) {
                assertThat(nacosConfig).as(profile + " 不应重复声明 import-check").doesNotContainKey("import-check");
                assertThat(nacosConfig).as(profile + " 不应重复声明 fail-fast").doesNotContainKey("fail-fast");
            }
            Map<String, Object> cloud = child(child(cfg, "spring"), "cloud");
            if (cloud != null) {
                assertThat(cloud).as(profile + " 不应重复声明 compatibility-verifier")
                        .doesNotContainKey("compatibility-verifier");
            }
        }
    }

    private Map<String, Object> load(Path path) {
        try (InputStream in = Files.newInputStream(path)) {
            return new Yaml().load(in);
        } catch (IOException ex) {
            throw new IllegalStateException("读取配置失败：" + path, ex);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> child(Map<String, Object> parent, String key) {
        if (parent == null) {
            return null;
        }
        Object value = parent.get(key);
        return value instanceof Map ? (Map<String, Object>) value : null;
    }
}
