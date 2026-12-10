package com.enterprise.kb.observability;

import com.enterprise.kb.common.observability.ObservabilityTagConst;
import com.enterprise.kb.testkit.RepoPaths;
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
 * 【P6-03】指标 / 链路标签白名单"常量类 ↔ application.yml"一致性守卫。
 *
 * <p>背景：P6-03 给 Milvus 状态机加了 {@code to}、{@code level} 两个标签，
 * 常量类已登记，但 {@code application.yml} 里是<b>显式枚举</b>的白名单，
 * Spring 绑定时会整体覆盖常量默认值——结果运行期标签仍被 {@code sanitize} 丢弃，
 * Prometheus 上只剩一条无维度曲线。这类"改了常量、忘了 yaml"的漂移在单测里看不出来，
 * 只有实机抓指标才会暴露。</p>
 *
 * <p>本测试直接读交付用的 {@code application.yml}，断言常量清单里的每一项都在 yaml 中，
 * 让漂移在 CI 阶段就红。注意它只校验"yaml ⊇ 常量"，允许 yaml 多出少量历史键。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("P6-03 标签白名单：常量类与 application.yml 不得漂移")
class ObservabilityTagWhitelistSyncTest {

    @Test
    @DisplayName("TC-P603-W1 指标白名单：常量类每一项都在 application.yml 中")
    void metricWhitelistCoversConstants() throws IOException {
        List<String> yml = yamlList("tag-whitelist");
        assertThat(yml)
                .as("application.yml 的 app.base.metrics.tag-whitelist 必须覆盖 ObservabilityTagConst.METRIC_TAG_WHITELIST")
                .containsAll(ObservabilityTagConst.METRIC_TAG_WHITELIST);
    }

    @Test
    @DisplayName("TC-P603-W2 链路白名单：常量类每一项都在 application.yml 中")
    void spanWhitelistCoversConstants() throws IOException {
        List<String> yml = yamlList("span-tag-whitelist");
        assertThat(yml)
                .as("application.yml 的 app.base.tracing.span-tag-whitelist 必须覆盖 ObservabilityTagConst.SPAN_TAG_WHITELIST")
                .containsAll(ObservabilityTagConst.SPAN_TAG_WHITELIST);
    }

    @Test
    @DisplayName("TC-P603-W3 P6-03 新增的 to / level 必须真实出现在生效清单里")
    void p603TagsPresent() throws IOException {
        List<String> metric = yamlList("tag-whitelist");
        assertThat(metric).contains("to", "level");
    }

    @SuppressWarnings("unchecked")
    private List<String> yamlList(String key) throws IOException {
        Path file = RepoPaths.resourcesDir().resolve("application.yml");
        assertThat(Files.isRegularFile(file)).as("application.yml 应存在：%s", file).isTrue();
        try (InputStream in = Files.newInputStream(file)) {
            Map<String, Object> root = new Yaml().load(in);
            Map<String, Object> node = root;
            for (String segment : new String[]{"app", "base", key.startsWith("span") ? "tracing" : "metrics"}) {
                Object next = node == null ? null : node.get(segment);
                if (!(next instanceof Map)) {
                    return List.of();
                }
                node = (Map<String, Object>) next;
            }
            Object list = node == null ? null : node.get(key);
            return list instanceof List<?> raw
                    ? raw.stream().map(String::valueOf).toList()
                    : List.of();
        }
    }
}
