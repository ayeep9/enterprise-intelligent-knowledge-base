package com.enterprise.kb.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/**
 * 【E-05】docker profile 专项校验：无 Nacos 实例的部署必须"不导入、不校验、不崩"。
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
class DockerProfileNacosCheckTest {

    private static final Path DOCKER = ConfigTestResources.resourcesDir().resolve("application-docker.yml");

    @Test
    void dockerProfileHasNoNacosImport() {
        Map<String, Object> cfg = load();

        Object imports = nested(cfg, "spring", "config", "import");
        assertThat(imports).as("docker 编排不含 Nacos，不得声明 nacos: 导入").isNull();
    }

    @Test
    void dockerProfileDoesNotDuplicateSwitchesFromBase() {
        Map<String, Object> cfg = load();

        assertThat(nested(cfg, "spring", "cloud")).as("开关已收敛到 application.yml").isNull();
    }

    @Test
    void dockerProfileStillPointsAtContainerHosts() {
        Map<String, Object> cfg = load();

        assertThat(String.valueOf(nested(cfg, "spring", "datasource", "url")))
                .as("容器内必须用服务名互访").contains("${KB_DB_HOST:mysql}");
    }

    private Map<String, Object> load() {
        try (InputStream in = Files.newInputStream(DOCKER)) {
            return new Yaml().load(in);
        } catch (Exception ex) {
            throw new IllegalStateException("读取 docker profile 失败", ex);
        }
    }

    @SuppressWarnings("unchecked")
    private Object nested(Map<String, Object> root, String... keys) {
        Object current = root;
        for (String key : keys) {
            if (!(current instanceof Map)) {
                return null;
            }
            current = ((Map<String, Object>) current).get(key);
        }
        return current instanceof Map && ((Map<?, ?>) current).isEmpty() ? null : current;
    }
}
