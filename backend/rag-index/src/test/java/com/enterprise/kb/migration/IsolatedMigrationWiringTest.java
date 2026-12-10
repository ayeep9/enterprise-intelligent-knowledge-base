package com.enterprise.kb.migration;

import static org.assertj.core.api.Assertions.assertThat;

import com.enterprise.kb.testkit.RepoPaths;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/**
 * 【P4-04】隔离编排的版本化迁移开关接线校验。
 *
 * <p><b>为什么需要这个用例</b>：P4-03 加 SQL 时发现隔离库没有 {@code kb_schema_migration} 表，
 * 新脚本必须手工 {@code docker exec mysql < xxx.sql}——漏一次就是运行期
 * {@code Unknown column 'session_id'}。这类"编排与 profile 没接上"的问题编译器看不见、
 * 单元测试也看不见，只能靠直接读真实配置文件断言。</p>
 *
 * <p><b>口径</b>：只断言"开关被注入且默认值为 true"，不断言迁移脚本内容——
 * 脚本由 {@code SchemaMigrationRunner} 按版本执行，属于 E-05 的覆盖面。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
class IsolatedMigrationWiringTest {

    /** 【P6-01】模块化后工作目录是各子模块，仓库根由 RepoPaths 往上逐级探测。 */
    private static final Path REPO_ROOT = RepoPaths.repoRoot();

    private static Object loadYaml(Path path) throws Exception {
        try (InputStream in = Files.newInputStream(path)) {
            return new Yaml().load(in);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> backendEnv(Path composeFile) throws Exception {
        Map<String, Object> root = (Map<String, Object>) loadYaml(composeFile);
        Map<String, Object> services = (Map<String, Object>) root.get("services");
        Map<String, Object> backend = (Map<String, Object>) services.get("backend");
        assertThat(backend).as("compose 里必须有 backend 服务：%s", composeFile).isNotNull();
        return (Map<String, Object>) backend.get("environment");
    }

    @Test
    @DisplayName("TC-MW01 隔离栈 backend 注入了迁移开关，且默认开启")
    void isolatedBackendEnablesMigrationByDefault() throws Exception {
        Map<String, Object> env = backendEnv(REPO_ROOT.resolve("docker/isolated/docker-compose.yml"));

        // 迁移由后端 SchemaMigrationRunner 执行，所以开关必须挂在 backend 上；挂 mysql 上无效。
        assertThat(env).containsKey("APP_MIGRATION_ENABLED");
        assertThat(String.valueOf(env.get("APP_MIGRATION_ENABLED")))
                .as("默认必须为 true，否则隔离栈又会退化成手工导 SQL")
                .isEqualTo("${APP_MIGRATION_ENABLED:-true}");
        assertThat(env).containsKey("APP_MIGRATION_FAIL_ON_ERROR");
    }

    @Test
    @DisplayName("TC-MW02 隔离 profile 的 app.migration 绑定同一个环境变量")
    void isolatedProfileBindsMigrationSwitch() throws Exception {
        Map<String, Object> root = cast(loadYaml(RepoPaths.resourcesDir().resolve("application-isolated.yml")));
        Map<String, Object> app = cast(root.get("app"));
        assertThat(app).as("application-isolated.yml 必须有 app 块").isNotNull();
        Map<String, Object> migration = cast(app.get("migration"));
        assertThat(migration).as("app.migration 必须显式声明在 profile 里").isNotNull();
        assertThat(String.valueOf(migration.get("enabled"))).isEqualTo("${APP_MIGRATION_ENABLED:true}");
        assertThat(String.valueOf(migration.get("fail-on-error"))).isEqualTo("${APP_MIGRATION_FAIL_ON_ERROR:true}");
    }

    @Test
    @DisplayName("TC-MW03 deploy 栈与隔离栈的键名和默认值保持一致，避免同类漂移")
    void deployStackUsesSameSwitchName() throws Exception {
        Map<String, Object> env = backendEnv(REPO_ROOT.resolve("deploy/docker-compose.yml"));
        assertThat(env).as("deploy 栈也必须注入迁移开关").containsKey("APP_MIGRATION_ENABLED");
        assertThat(String.valueOf(env.get("APP_MIGRATION_ENABLED")))
                .as("两套编排默认值必须一致，否则同一份 SQL 在两边行为不同")
                .isEqualTo("${APP_MIGRATION_ENABLED:-true}");
    }

    @Test
    @DisplayName("TC-MW04 .env.example 暴露该开关，运维能发现它")
    void envExampleDocumentsMigrationSwitch() throws Exception {
        String text = Files.readString(REPO_ROOT.resolve("docker/isolated/.env.example"), StandardCharsets.UTF_8);
        assertThat(text).contains("APP_MIGRATION_ENABLED=true");
        assertThat(text).contains("APP_MIGRATION_FAIL_ON_ERROR=true");
    }

    @Test
    @DisplayName("TC-MW05 迁移脚本目录里 34/35 两个 P4 脚本确实存在（防止只改配置忘了脚本）")
    void p4ScriptsExist() {
        List<String> expected = List.of(
                "34-rag-history-session-outbox.sql",
                "35-rag-outbox-ops.sql");
        for (String name : expected) {
            assertThat(Files.exists(RepoPaths.dbDir().resolve(name)))
                    .as("缺少迁移脚本：%s", name)
                    .isTrue();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object value) {
        return (Map<String, Object>) value;
    }
}
