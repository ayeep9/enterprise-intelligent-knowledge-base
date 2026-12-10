package com.enterprise.kb.ratelimit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ByteArrayResource;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 【P2-17】限流路径配置绑定单元测试（问题 B）。
 *
 * <p><b>缺陷背景</b>：{@code @Value("${kb.ratelimit.path-patterns:}")} 绑不上 YAML 数组
 * （列表在 {@code Environment} 里是 {@code path-patterns[0]/[1]} 索引键，
 * 不存在名为 {@code kb.ratelimit.path-patterns} 的键），因此配置永远取到默认空串、
 * 一直使用 {@code DEFAULT_PATTERNS}——"配置写了但不生效"。</p>
 *
 * <p>本类直接喂一段真实 YAML 给 {@link Binder}，验证改用 {@code @ConfigurationProperties}
 * 之后列表确实能绑定；同时覆盖"未配置回落默认值"与"显式配置完全接管"两条语义。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P2-17：限流路径配置绑定")
@org.junit.jupiter.api.Tag("unit")
class RateLimitPathPatternConfigTest {

    /** YAML 配置原文（与运维在 application-local.yml 里的写法完全一致） */
    private static final String YAML = """
            kb:
              ratelimit:
                enabled: true
                path-patterns:
                  - /api/documents/**
                  - /api/audit/**
                  - /api/documents/**
            """;

    // ==================================================================
    // TC-B1：YAML 数组可被绑定（修复点）
    // ==================================================================

    @Test
    @DisplayName("TC-B1：kb.ratelimit.path-patterns 的 YAML 数组可被 ConfigurationProperties 绑定")
    void shouldBindYamlList() throws Exception {
        RateLimitProperties properties = bind(YAML);

        assertThat(properties.getPathPatterns())
                .as("YAML 数组应被完整绑定（这正是 @Value 做不到的地方）")
                .containsExactly("/api/documents/**", "/api/audit/**", "/api/documents/**");
    }

    // ==================================================================
    // TC-B2：显式配置完全接管默认集合
    // ==================================================================

    @Test
    @DisplayName("TC-B2：显式配置的路径完全接管，不与内置默认集合合并")
    void configuredPatternsShouldOverrideDefaults() throws Exception {
        RateLimitConfig config = new RateLimitConfig(mock(RateLimitInterceptor.class), bind(YAML));

        List<String> effective = config.resolvePathPatterns();

        assertThat(effective)
                .as("去重后按配置顺序生效")
                .containsExactly("/api/documents/**", "/api/audit/**");
        assertThat(effective)
                .as("默认集合里的 chat/agent 不在配置中，即不应再被限流（覆盖而非合并）")
                .doesNotContain("/api/chat/**")
                .doesNotContain("/api/parse/task/*/retry");
    }

    // ==================================================================
    // TC-B3：未配置时回落内置默认集合（保留原有默认值）
    // ==================================================================

    @Test
    @DisplayName("TC-B3：未配置（或配置项全为空白）时回落到内置默认集合，行为与修复前一致")
    void emptyConfigShouldFallbackToDefaults() {
        RateLimitConfig config = new RateLimitConfig(mock(RateLimitInterceptor.class), new RateLimitProperties());
        assertThat(config.resolvePathPatterns())
                .as("不配置也必须安全：默认集合生效")
                .isEqualTo(RateLimitConfig.DEFAULT_PATTERNS);

        RateLimitProperties blank = new RateLimitProperties();
        blank.setPathPatterns(List.of("  ", ""));
        RateLimitConfig blankConfig = new RateLimitConfig(mock(RateLimitInterceptor.class), blank);
        assertThat(blankConfig.resolvePathPatterns())
                .as("全空白配置等价于未配置，避免'写错配置 → 一个接口都不限流'")
                .isEqualTo(RateLimitConfig.DEFAULT_PATTERNS);
    }

    // ==================================================================
    // TC-B4：默认集合内容回归（历史限流范围不缩水）
    // ==================================================================

    @Test
    @DisplayName("TC-B4：内置默认集合仍覆盖各阶段写入口（chat/向量死信/回收站/审计导出/解析任务）")
    void defaultPatternsShouldKeepHistoricalCoverage() {
        assertThat(RateLimitConfig.DEFAULT_PATTERNS).contains(
                "/api/chat/**",
                "/api/agent/**",
                "/api/rag/**",
                "/api/vector/dead-letters/*/retry",
                "/api/vector/dead-letters/retry-batch",
                "/api/kb/count/recalc/all",
                "/api/vector/dead-letters/batch/retry",
                "/api/vector/dead-letters/batch/archive",
                "/api/vector/dead-letters/batch/remove",
                "/api/vector/dead-letters/clean/run",
                "/api/kb/recycle/batch/restore",
                "/api/kb/recycle/batch/remove",
                "/api/doc/recycle/batch/restore",
                "/api/doc/recycle/batch/remove",
                "/api/audit/log/export",
                "/api/parse/task/*/retry",
                "/api/parse/dl/*/retry");
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    /**
     * 把 YAML 文本绑定为 {@link RateLimitProperties}。
     *
     * @param yaml YAML 文本
     * @return 绑定结果
     * @throws Exception 读取 YAML 失败
     */
    private RateLimitProperties bind(String yaml) throws Exception {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader()
                .load("test-yaml", new ByteArrayResource(yaml.getBytes(StandardCharsets.UTF_8)));
        assertThat(sources).as("YAML 应至少解析出一个 PropertySource").isNotEmpty();

        MutablePropertySources propertySources = new MutablePropertySources();
        sources.forEach(propertySources::addLast);

        return new Binder(ConfigurationPropertySources.from(propertySources))
                .bind("kb.ratelimit", Bindable.of(RateLimitProperties.class))
                .orElseGet(RateLimitProperties::new);
    }
}
