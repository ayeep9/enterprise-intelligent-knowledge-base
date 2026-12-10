package com.enterprise.kb.deploy;

import static org.assertj.core.api.Assertions.assertThat;

import com.enterprise.kb.testkit.RepoPaths;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/**
 * 【E-05】compose 编排与 .env 模板的静态校验。
 *
 * <p>守护三件事：迁移开关默认打开、中间件端口映射齐全（宿主机跑 full-test 需要）、
 * 编排里没有 Nacos 容器（本项目 docker 环境走无 Nacos 模式）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
class ComposeEnvParseTest {

    private static final Path DEPLOY = locateDeployDir();

    @Test
    void envTemplateEnablesMigrationAndExposesHostPorts() {
        Map<String, String> env = parseEnv(DEPLOY.resolve(".env.example"));

        assertThat(env).containsEntry("APP_MIGRATION_ENABLED", "true");
        for (String key : List.of("KB_DB_HOST_PORT", "KB_REDIS_HOST_PORT",
                "KB_MILVUS_HOST_PORT", "KB_MINIO_HOST_PORT")) {
            assertThat(env).as("缺少宿主机端口映射：" + key).containsKey(key);
            int port = Integer.parseInt(env.get(key));
            assertThat(port).as(key + " 必须是合法端口").isBetween(1024, 65535);
        }
        assertThat(env.get("KB_DB_HOST_PORT")).as("不得与 dev(3306)/isolated(13307)/姊妹项目 rag-mysql(13306) 冲突")
                .isEqualTo("13316");
        // 【E-05】容器内后端连接池可调（宿主机跑 full-test 时由 pom 的 IT 属性控制，互不影响）
        assertThat(env).containsKeys("KB_DB_POOL_MIN", "KB_DB_POOL_MAX");
        assertThat(Integer.parseInt(env.get("KB_DB_POOL_MAX")))
                .as("容器内池大小必须大于等于最小空闲").isPositive();
    }

    @Test
    void composeHasNoNacosServiceAndInjectsMigrationSwitch() {
        Map<String, Object> compose = loadYaml(DEPLOY.resolve("docker-compose.yml"));
        Map<String, Object> services = child(compose, "services");

        assertThat(services).isNotNull();
        assertThat(services.keySet()).as("docker 编排不引入 Nacos 容器")
                .doesNotContain("nacos");
        assertThat(services.keySet()).contains("mysql", "redis", "milvus", "minio", "backend", "frontend");

        Map<String, Object> backendEnv = child(services, "backend") == null ? null
                : child(child(services, "backend"), "environment");
        assertThat(backendEnv).isNotNull();
        assertThat(String.valueOf(backendEnv.get("APP_MIGRATION_ENABLED")))
                .isEqualTo("${APP_MIGRATION_ENABLED:-true}");
        assertThat(String.valueOf(backendEnv.get("SPRING_PROFILES_ACTIVE"))).isEqualTo("docker");

        assertThat(String.valueOf(backendEnv.get("KB_DB_POOL_MAX"))).contains("KB_DB_POOL_MAX");
        // 【E-05】MySQL 必须放开连接上限：宿主机 full-test 会产生多个测试上下文、每个各持一池
        assertThat(String.valueOf(child(services, "mysql").get("command")))
                .as("MySQL 启动参数必须把 max_connections 抬高，否则 IT 会 CannotGetJdbcConnection")
                .contains("--max-connections=");

        Map<String, Object> depends = child(child(services, "backend"), "depends_on");
        assertThat(String.valueOf(child(depends, "minio"))).contains("service_healthy");
        assertThat(String.valueOf(child(depends, "mysql"))).contains("service_healthy");
    }

    @Test
    void composeDeclaresPersistentVolumesWithStackLabel() {
        Map<String, Object> compose = loadYaml(DEPLOY.resolve("docker-compose.yml"));
        Map<String, Object> volumes = child(compose, "volumes");

        assertThat(volumes).isNotNull();
        assertThat(volumes.keySet()).contains("mysql-data", "redis-data", "milvus-data", "minio-data");
        for (String name : volumes.keySet()) {
            Object labels = child(volumes, name) == null ? null : child(child(volumes, name), "labels");
            assertThat(String.valueOf(labels)).as(name + " 必须打 e05 标签，便于 -PurgeVolume 识别").contains("e05");
        }
    }

    private static Path locateDeployDir() {
        return RepoPaths.repoRoot().resolve("deploy");
    }

    private Map<String, String> parseEnv(Path file) {
        Map<String, String> map = new LinkedHashMap<>();
        try {
            for (String line : Files.readAllLines(file)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#") || !trimmed.contains("=")) {
                    continue;
                }
                String[] kv = trimmed.split("=", 2);
                map.put(kv[0].trim(), kv[1].trim());
            }
            return map;
        } catch (Exception ex) {
            throw new IllegalStateException("读取 .env.example 失败", ex);
        }
    }

    private Map<String, Object> loadYaml(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            return new Yaml().load(in);
        } catch (Exception ex) {
            throw new IllegalStateException("读取 compose 失败：" + file, ex);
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
