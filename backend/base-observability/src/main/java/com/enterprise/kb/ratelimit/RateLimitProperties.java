package com.enterprise.kb.ratelimit;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 【P2-17】接口限流配置（{@code kb.ratelimit.*}）。
 *
 * <p><b>为什么要有这个类</b>：限流的"路径范围"原先用
 * {@code @Value("${kb.ratelimit.path-patterns:}")} 注入 {@code List<String>}——
 * 这条写法<b>绑不上 YAML 数组</b>。YAML 列表在 {@code Environment} 里是
 * {@code kb.ratelimit.path-patterns[0]}、{@code [1]} 这样的索引键，
 * 不存在名为 {@code kb.ratelimit.path-patterns} 的键，于是 {@code @Value} 永远取到默认空串，
 * 代码里的 {@code DEFAULT_PATTERNS} 一直被使用：配置"看起来写了、实际没生效"。
 * 这类静默失效最危险的地方在于——限流看似在跑，运维改配置却毫无反应。</p>
 *
 * <p>改用 {@code @ConfigurationProperties} 后，候选键会被 Spring Boot 的宽松绑定
 * 收集成列表，YAML 数组、properties 的 {@code [0]/[1]} 索引写法、逗号分隔写法都能生效。</p>
 *
 * <p><b>为什么只放 {@code path-patterns} 一个字段</b>：窗口、阈值、开关这些<b>标量</b>参数
 * 用 {@code @Value} 本来就能正确绑定，留在 {@link RateLimitInterceptor} 上可以
 * 与历史配置文件（{@code application-local.yml} 等）保持兼容，也避免同一个键出现两处定义。
 * 本类只承载"原来绑不上的那一项"，改动面最小。</p>
 *
 * <p><b>空值语义</b>：未配置或配置为空 → 由 {@link RateLimitConfig#resolvePathPatterns()}
 * 回落到内置默认集合（保证"不配置也安全"）；一旦显式配置 → <b>完全接管</b>，
 * 与默认集合不合并（列表按下标合并会得到"半默认半自定义"的怪结果，
 * 详见 P2-17 文档的根因分析）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.ratelimit")
public class RateLimitProperties {

    /**
     * 需要限流的路径模式（Ant 风格），例如 {@code /api/chat/**}。
     *
     * <p>为空表示"使用 {@link RateLimitConfig} 的内置默认集合"。</p>
     */
    private List<String> pathPatterns = new ArrayList<>();
}
