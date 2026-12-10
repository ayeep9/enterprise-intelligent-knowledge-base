package com.enterprise.kb.infrastructure.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.enterprise.kb.testkit.RepoPaths;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 【P5-03】YAML 缩进审计工具的自我验证。
 *
 * <p>分两部分：</p>
 * <ol>
 *   <li><b>真配置必须通过</b>：扫 {@code backend/src/main/resources} 下所有
 *       {@code application*.yml}——这条用例是回归护栏，今后谁再把 {@code app.rag.*}
 *       缩进写错，这里会先红；</li>
 *   <li><b>工具本身能抓错</b>：用临时目录造 4 空格错层、重复顶层 key、Tab、奇数缩进，
 *       逐一断言工具能报出来（否则"绿"只是因为它什么都不查）。</li>
 * </ol>
 *
 * <p>{@code @Tag("audit")}：本类只做静态文件检查、不需要 24MB 模型二进制，
 * 但也不该在每次 {@code fast-test} 里跑（它扫的是真实配置文件，属于"发布前体检"）。
 * 通过 {@code -Pmodel-test} 或 {@code scripts/audit-yaml-indent.sh} 触发。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("audit")
class ConfigYamlAuditorTest {

    /** 【P6-01】配置随 app-boot 模块走，路径由 RepoPaths 统一解析。 */
    private static final Path RESOURCES = RepoPaths.resourcesDir();

    @Test
    void realApplicationYamlsPassAudit() {
        ConfigYamlAuditor.Report report = ConfigYamlAuditor.auditDirectory(RESOURCES);

        assertThat(report.files())
                .as("至少要扫到 application.yml 本身，扫到 0 个文件说明路径不对（surefire cwd=%s）",
                        Path.of(".").toAbsolutePath())
                .isGreaterThan(0);
        System.out.println(report.describe());
        assertThat(report.violations())
                .as("真实配置不允许出现缩进错层 / 重复顶层 key：\n%s", report.describe())
                .isEmpty();
    }

    @Test
    void detectsMisplacedAppRagIndentation(@TempDir Path dir) throws IOException {
        // 模拟 P5-02 的真实事故：app: 先写 base:，随后 rag: 用了 4 空格 → 被解析成 app.base.rag.*
        Path file = dir.resolve("application-bad.yml");
        Files.writeString(file, """
                app:
                  base:
                    name: kb
                    rag:
                      retrieval:
                        enabled: false
                """, StandardCharsets.UTF_8);

        List<ConfigYamlAuditor.Violation> violations = ConfigYamlAuditor.auditFile(file);

        assertThat(violations).isNotEmpty();
        assertThat(violations)
                .as("必须报出『错层』而不是只报语法问题")
                .anySatisfy(violation -> {
                    assertThat(violation.path()).startsWith("app.base.rag");
                    assertThat(violation.reason()).contains("缩进错层");
                    assertThat(violation.expected()).contains("app.rag.");
                });
    }

    @Test
    void detectsDuplicateTopLevelKey(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("application-dup.yml");
        Files.writeString(file, """
                app:
                  rag:
                    model: x
                app:
                  base:
                    name: y
                """, StandardCharsets.UTF_8);

        List<ConfigYamlAuditor.Violation> violations = ConfigYamlAuditor.auditFile(file);

        assertThat(violations).anySatisfy(violation ->
                assertThat(violation.reason()).contains("顶层 key 重复"));
    }

    @Test
    void detectsTabIndent(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("application-tab.yml");
        Files.writeString(file, "app:\n\trag:\n    model: x\n", StandardCharsets.UTF_8);

        List<ConfigYamlAuditor.Violation> violations = ConfigYamlAuditor.auditFile(file);

        assertThat(violations).anySatisfy(violation ->
                assertThat(violation.reason()).contains("Tab"));
    }

    @Test
    void detectsOddIndent(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("application-odd.yml");
        Files.writeString(file, "app:\n   rag:\n     model: x\n", StandardCharsets.UTF_8);

        List<ConfigYamlAuditor.Violation> violations = ConfigYamlAuditor.auditFile(file);

        assertThat(violations).anySatisfy(violation ->
                assertThat(violation.reason()).contains("2 的倍数"));
    }

    @Test
    void passesCleanYaml(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("application-good.yml");
        Files.writeString(file, """
                app:
                  rag:
                    retrieval:
                      enabled: false
                    model:
                      embedding-provider: hashing
                """, StandardCharsets.UTF_8);

        assertThat(ConfigYamlAuditor.auditFile(file)).isEmpty();
    }
}
