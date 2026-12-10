package com.enterprise.kb.rag.retrieval;

import com.enterprise.kb.testkit.RepoPaths;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P4-07】旧检索配置前缀审计（CI 卡口预埋）。
 *
 * <p><b>为什么用 Java 用例而不是 Maven exec/antrun 调 shell 脚本</b>：
 * 本项目构建是离线的（{@code mvn -o}），本地仓库既没有 {@code exec-maven-plugin}，
 * 也没有 antrun 依赖的 {@code org/apache/ant}；硬加插件会在别人机器上直接构建失败。
 * 而 snakeyaml 已经是生产依赖，用 JUnit 读 yaml 做审计零新增依赖、零网络。</p>
 *
 * <p><b>两种模式</b>：</p>
 * <ul>
 *     <li>默认（{@code rag.audit.strict=false}）：只打印清单并<b>不失败</b>——
 *         迁移期天天红着一条流水线，团队就会习惯性忽略它；</li>
 *     <li>{@code -Drag.audit.strict=true}：发现任何旧前缀生效键即断言失败，用于"迁移完成后"的强卡口。</li>
 * </ul>
 *
 * <p><b>为什么只扫"生效键"</b>：yaml 注释行不会被解析，因此 {@code # kb.rag.hybrid.mode} 这类
 * 说明样例天然不计入——这与 {@code scripts/config-audit-legacy-rag.sh} 的 active 口径一致。</p>
 *
 * @author 企业智能知识库项目组
 */
class LegacyConfigAuditTest {

    /** 旧前缀（P4-04 起被 app.rag.retrieval.* 取代）。 */
    private static final List<String> LEGACY_PREFIXES = List.of("kb.rag.hybrid.", "kb.retrieval.");

    /** 严格模式开关：由 pom 的 ci-check profile 通过 systemPropertyVariables 注入。 */
    private static final String STRICT_PROPERTY = "rag.audit.strict";

    /**
     * 审计 profile 里的旧前缀生效键。
     *
     * @throws IOException 读文件失败
     */
    @Test
    void auditLegacyRetrievalKeys() throws IOException {
        Map<String, List<String>> byFile = new LinkedHashMap<>();
        TreeSet<String> all = new TreeSet<>();
        for (Path file : profileFiles()) {
            List<String> hits = flattenKeys(readYaml(file)).stream()
                    .filter(LegacyConfigAuditTest::isLegacy)
                    .sorted()
                    .collect(Collectors.toList());
            if (!hits.isEmpty()) {
                byFile.put(file.getFileName().toString(), hits);
                all.addAll(hits);
            }
        }

        System.out.println("【P4-07 CONFIG-AUDIT】扫描目录=" + resourcesDir().toAbsolutePath());
        if (all.isEmpty()) {
            System.out.println("【P4-07 CONFIG-AUDIT】未发现旧前缀生效键，迁移已完成 ✅");
        } else {
            byFile.forEach((file, keys) -> {
                System.out.println("【P4-07 CONFIG-AUDIT】" + file + " 命中 " + keys.size() + " 项：");
                keys.forEach(key -> System.out.println("    - " + key));
            });
            System.out.println("【P4-07 CONFIG-AUDIT】合计 " + all.size() + " 项旧键；"
                    + "迁移到 app.rag.retrieval.* 并确认启动 WARN 消失后，删除旧键即可开启强卡口");
        }

        boolean strict = Boolean.parseBoolean(System.getProperty(STRICT_PROPERTY, "false"));
        if (strict) {
            assertThat(all)
                    .as("严格模式下禁止出现旧检索配置前缀（%s），请迁移到 app.rag.retrieval.*",
                            String.join(", ", LEGACY_PREFIXES))
                    .isEmpty();
        } else {
            // 非严格模式：只要求审计本身能跑通（文件存在即可），不因存量旧键拦流水线
            assertThat(profileFiles()).as("未找到任何 application*.yml，审计逻辑失效").isNotEmpty();
        }
    }

    /**
     * 审计器自检：嵌套 yaml 必须被展开成点分路径，且注释不参与。
     */
    @Test
    void flattenProducesDottedPathsAndIgnoresComments() {
        String yaml = String.join("\n",
                "kb:",
                "  rag:",
                "    hybrid:",
                "      # mode: hybrid   ← 注释不计入",
                "      mode: vector_only",
                // 旧键是顶层 kb.retrieval.*，不是 kb.rag.retrieval.*（后者是本项目自己的历史前缀之外的另一组）
                "  retrieval:",
                "    enabled: true",
                "    nested:",
                "      deep: 3",
                "app:",
                "  rag:",
                "    retrieval:",
                "      enabled: true");

        List<String> keys = flattenKeys(new Yaml().load(yaml));

        assertThat(keys)
                .contains("kb.rag.hybrid.mode", "kb.retrieval.enabled", "kb.retrieval.nested.deep",
                        "app.rag.retrieval.enabled")
                .doesNotContain("kb.rag.hybrid", "kb.retrieval", "app.rag.retrieval");
        assertThat(keys.stream().filter(LegacyConfigAuditTest::isLegacy).collect(Collectors.toList()))
                .as("只应命中 kb.rag.hybrid.* 与 kb.retrieval.*，不能误伤 app.rag.retrieval.*")
                .containsExactlyInAnyOrder("kb.rag.hybrid.mode", "kb.retrieval.enabled",
                        "kb.retrieval.nested.deep");
    }

    // ------------------------------------------------------------------ 工具

    /**
     * 判定是否旧前缀的"叶子键"。
     *
     * <p>必须排除 {@code kb.retrieval} 这种父节点：父节点本身没有值，算进去会让数量虚高。</p>
     *
     * @param key 点分路径
     * @return true 表示旧前缀下的具体配置项
     */
    private static boolean isLegacy(String key) {
        for (String prefix : LEGACY_PREFIXES) {
            if (key.startsWith(prefix) && key.length() > prefix.length()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 把嵌套 Map 展开成点分叶子路径。
     *
     * @param node yaml 根节点
     * @return 叶子键列表
     */
    @SuppressWarnings("unchecked")
    private static List<String> flattenKeys(Object node) {
        List<String> keys = new ArrayList<>();
        collect("", node, keys);
        return keys;
    }

    @SuppressWarnings("unchecked")
    private static void collect(String prefix, Object node, List<String> out) {
        if (!(node instanceof Map)) {
            if (!prefix.isEmpty()) {
                out.add(prefix);
            }
            return;
        }
        for (Map.Entry<Object, Object> entry : ((Map<Object, Object>) node).entrySet()) {
            String key = String.valueOf(entry.getKey());
            String path = prefix.isEmpty() ? key : prefix + "." + key;
            collect(path, entry.getValue(), out);
        }
    }

    private static Map<Object, Object> readYaml(Path file) throws IOException {
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            Object loaded = new Yaml().load(reader);
            if (loaded instanceof Map) {
                return (Map<Object, Object>) loaded;
            }
            return Map.of();
        }
    }

    /**
     * 待扫描的 profile 文件（{@code src/main/resources/application*.yml}）。
     *
     * @return 文件列表（按名字排序，输出稳定）
     * @throws IOException 列目录失败
     */
    private static List<Path> profileFiles() throws IOException {
        Path dir = resourcesDir();
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.list(dir)) {
            return stream.filter(path -> {
                        String name = path.getFileName().toString();
                        return name.startsWith("application") && name.endsWith(".yml");
                    })
                    .sorted()
                    .collect(Collectors.toList());
        }
    }

    /**
     * 资源目录（【P6-01】之后统一在 app-boot 模块下，由 {@link RepoPaths} 解析）。
     *
     * <p>{@code -Drag.audit.dir=...} 可覆盖：用于 CI 里对"另一套配置目录"做同样的审计，
     * 也让本用例能在临时空目录上验证"无旧键时严格模式通过"。</p>
     *
     * @return 目录
     */
    private static Path resourcesDir() {
        String override = System.getProperty("rag.audit.dir", "");
        if (!override.isBlank()) {
            return Paths.get(override);
        }
        return RepoPaths.resourcesDir();
    }
}
