package com.enterprise.kb.testkit;

import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.common.error.ErrorCode;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【E-04】验证"分层测试 + 覆盖率体系"本身：pom 配置、排除清单、双报告路径、warn-only 检查。
 *
 * <p>本类不启动 Spring、不连中间件，属 unit 层；它守护的是构建配置，而不是业务逻辑。</p>
 */
@Tag("unit")
class JacocoLayerTest {

    /** 【P6-01】构建配置在聚合根 {@code backend/pom.xml}，各子模块的 pom 只声明依赖。 */
    private static final Path POM = RepoPaths.repoRoot().resolve("backend").resolve("pom.xml");

    @Test
    void fastTestProfileOnlyRunsUnitAndKeepsUnitReport() throws Exception {
        Document doc = parsePom();
        Element fast = profile(doc, "fast-test");
        assertThat(fast).as("fast-test profile 必须存在").isNotNull();

        // fast-test：surefire 排除 integration + model + audit
        // P5-02：model 组需要 24MB 模型二进制（ModelBundleCheckTest / OnnxRealModelTest），
        // 日常门禁不能依赖二进制，因此与 integration 一起排除，只在 -Pfull-test / -Pmodel-test 里跑。
        // P5-03：audit 组（ConfigYamlAuditorTest）扫真实配置，属发布前体检，同理排除。
        Element surefire = firstByTag(fast, "artifactId", "maven-surefire-plugin")
                .getParentNode() instanceof Element plugin ? (Element) plugin : null;
        assertThat(surefire).as("fast-test 应配置 surefire").isNotNull();
        assertThat(text(surefire, "excludedGroups")).isEqualTo("integration,model,audit");

        // fast-test 不应启用 failsafe（否则会顺带跑 IT）
        assertThat(fast.getElementsByTagName("maven-failsafe-plugin").getLength())
                .as("fast-test 不得启用 failsafe").isZero();
    }

    @Test
    void fullTestProfileSplitsUnitAndIntegrationIntoTwoReports() throws Exception {
        Document doc = parsePom();
        Element full = profile(doc, "full-test");
        assertThat(full).as("full-test profile 必须存在").isNotNull();

        // UT 交给 surefire，IT 交给 failsafe，二者分组互斥 → 不重复执行
        Element surefire = parentOf(firstByTag(full, "artifactId", "maven-surefire-plugin"));
        Element failsafe = parentOf(firstByTag(full, "artifactId", "maven-failsafe-plugin"));
        assertThat(text(surefire, "excludedGroups")).isEqualTo("integration");
        assertThat(text(failsafe, "groups")).isEqualTo("integration");
        assertThat(text(failsafe, "skipITs")).isEqualTo("false");

        // 两套报告/exec 由全局 jacoco 插件配置承载（profile 里不重复声明），此处断言其隔离性
        Element jacoco = parentOf(firstByTag(doc.getDocumentElement(), "artifactId", "jacoco-maven-plugin"));
        List<String> outputDirs = allText(jacoco, "outputDirectory");
        assertThat(outputDirs).anyMatch(d -> d.endsWith("site/jacoco-unit"));
        assertThat(outputDirs).anyMatch(d -> d.endsWith("site/jacoco-it"));

        List<String> dataFiles = allText(jacoco, "dataFile");
        assertThat(dataFiles).anyMatch(d -> d.endsWith("jacoco-unit.exec"));
        assertThat(dataFiles).anyMatch(d -> d.endsWith("jacoco-it.exec"));
    }

    @Test
    void exclusionRulesSkipControllerDtoEnumsAndDocConfig() throws Exception {
        Document doc = parsePom();
        Element jacoco = parentOf(firstByTag(doc.getDocumentElement(), "artifactId", "jacoco-maven-plugin"));
        assertThat(jacoco).as("jacoco 插件必须存在").isNotNull();

        List<String> excludes = allText(jacoco, "exclude");
        assertThat(excludes).isNotEmpty();
        assertThat(excludes).anyMatch(e -> e.contains("controller/"));
        assertThat(excludes).anyMatch(e -> e.contains("dto/"));
        assertThat(excludes).anyMatch(e -> e.contains("enums/"));
        assertThat(excludes).anyMatch(e -> e.contains("common/doc/"));
        assertThat(excludes).anyMatch(e -> e.contains("probe/"));
        assertThat(excludes).anyMatch(e -> e.contains("*Properties.class"));
        // 测试基类不能被排除，否则 TC-JC04 失效
        assertThat(excludes).noneMatch(e -> e.contains("testkit/"));
    }

    @Test
    void unitTestBaseHelpersAreTestableWithoutSpring() {
        UnitTestBase base = new UnitTestBase() { };

        Result<Void> ok = Result.ok();
        base.assertSuccess(ok);

        Result<Void> failed = base.failureOf(ErrorCode.RATE_LIMIT_EXCEEDED, "qps 超限", "/api/rag/query");
        base.assertFailure(failed, ErrorCode.RATE_LIMIT_EXCEEDED);
        assertThat(failed.getDetail()).isEqualTo("qps 超限");
        assertThat(failed.getPath()).isEqualTo("/api/rag/query");

        // traceId 由过滤器/异常处理器回填（E-02），基类助手只做非空校验
        failed.setTraceId("jc-04-trace");
        base.assertTraceIdPresent(failed);

        base.assertSameElements(List.of("fast-test", "full-test"), List.of("fast-test", "full-test"));
    }

    @Test
    void jacocoCheckIsWarnOnlyAndNotBoundOutsideFullTest() throws Exception {
        Document doc = parsePom();
        Element jacoco = parentOf(firstByTag(doc.getDocumentElement(), "artifactId", "jacoco-maven-plugin"));

        // 默认构建（无 profile）不得绑定 check 目标 —— 保证老脚本行为不变
        assertThat(goalsOf(jacoco)).doesNotContain("check");

        Element full = profile(doc, "full-test");
        List<String> fullGoals = goalsOf(full);
        assertThat(fullGoals).contains("check");
        // warn-only：失败不中断构建
        assertThat(allText(full, "haltOnFailure")).containsExactly("false");
    }

    @Test
    void coverageReportsAreHtmlAndXmlFriendly() throws Exception {
        Document doc = parsePom();
        Element jacoco = parentOf(firstByTag(doc.getDocumentElement(), "artifactId", "jacoco-maven-plugin"));

        // report 目标同时服务两套执行器（unit: test 阶段 / it: verify 阶段）
        assertThat(goalsOf(jacoco)).contains("report", "report-integration", "prepare-agent",
                "prepare-agent-integration");

        List<String> excludes = allText(jacoco, "exclude");
        for (String excluded : List.of("controller/", "dto/", "enums/")) {
            assertThat(excludes.stream().anyMatch(e -> e.contains(excluded)))
                    .as("排除清单应覆盖 %s", excluded).isTrue();
        }

        // jacoco 默认产出 html + xml + csv；此处显式断言报告目录存在配置（运行期由 jacoco 生成）
        List<String> outputDirs = allText(jacoco, "outputDirectory");
        assertThat(outputDirs).containsExactlyInAnyOrder(
                "${project.build.directory}/site/jacoco-unit",
                "${project.build.directory}/site/jacoco-it");
    }

    // ---------- helpers ----------

    private Document parsePom() throws Exception {
        assertThat(POM.toFile()).as("聚合根 pom 必须存在：%s", POM).exists();
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(false);
        Document doc = factory.newDocumentBuilder().parse(POM.toFile());
        doc.getDocumentElement().normalize();
        return doc;
    }

    private Element profile(Document doc, String id) {
        NodeList profiles = doc.getElementsByTagName("profile");
        for (int i = 0; i < profiles.getLength(); i++) {
            Element p = (Element) profiles.item(i);
            if (id.equals(text(p, "id"))) {
                return p;
            }
        }
        return null;
    }

    private Element firstByTag(Element scope, String tag, String expectedArtifactId) {
        NodeList nodes = scope.getElementsByTagName(tag);
        for (int i = 0; i < nodes.getLength(); i++) {
            Element e = (Element) nodes.item(i);
            if (expectedArtifactId.equals(e.getTextContent().trim())) {
                return e;
            }
        }
        return null;
    }

    private Element parentOf(Element e) {
        return e == null ? null : (Element) e.getParentNode();
    }

    private String text(Element scope, String tag) {
        NodeList nodes = scope.getElementsByTagName(tag);
        return nodes.getLength() == 0 ? null : nodes.item(0).getTextContent().trim();
    }

    private List<String> allText(Element scope, String tag) {
        NodeList nodes = scope.getElementsByTagName(tag);
        List<String> values = new ArrayList<>();
        for (int i = 0; i < nodes.getLength(); i++) {
            values.add(nodes.item(i).getTextContent().trim());
        }
        return values;
    }

    private List<String> goalsOf(Element scope) {
        if (scope == null) {
            return List.of();
        }
        return allText(scope, "goal");
    }
}
