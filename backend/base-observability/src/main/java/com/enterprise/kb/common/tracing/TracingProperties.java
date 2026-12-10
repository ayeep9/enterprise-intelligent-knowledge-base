package com.enterprise.kb.common.tracing;

import com.enterprise.kb.common.observability.ObservabilityTagConst;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.cloud.context.config.annotation.RefreshScope;

import java.util.ArrayList;
import java.util.List;

/**
 * 【E-12】链路追踪配置（{@code app.base.tracing}）。
 *
 * <p><b>默认关闭</b>：{@code enabled=false} 时本组配置不产生任何 Bean，请求链路完全沿用
 * E-02 的 {@code TraceIdFilter} + {@code TraceContext}（MDC 键 {@code traceId}），
 * 日志、指标、响应头与 E-11 基线逐字一致。</p>
 *
 * <p><b>为什么不用 Spring Boot 自带的 tracing 自动配置</b>：Boot 的
 * {@code management.tracing.enabled} 是全局开关，只要桥接包在类路径上就会创建
 * {@code Tracer}/{@code ObservationRegistry}，无法做到"默认关闭、关闭时零 Bean"。
 * 因此 base 配置里显式写 {@code management.tracing.enabled: false} 关掉自动配置，
 * 由 {@link TracingAutoConfiguration} 在 {@code app.base.tracing.enabled=true} 时自行装配。</p>
 *
 * <p><b>校验策略</b>：与 E-06/E-08/E-11 一致——非法值只回落默认并 WARN，不阻断启动。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@RefreshScope
@ConfigurationProperties(prefix = TracingProperties.PREFIX)
public class TracingProperties {

    /** 配置前缀 */
    public static final String PREFIX = "app.base.tracing";

    /** 采样器：常量采样（全采样 / 全丢弃） */
    public static final String SAMPLER_CONSTANT = "CONSTANT";

    /** 采样器：比例采样 */
    public static final String SAMPLER_RATIO = "RATIO";

    /** 比例采样默认值（与任务书一致） */
    public static final double DEFAULT_SAMPLE_RATIO = 0.1D;

    /**
     * Span 标签默认白名单：<b>唯一源在 {@link ObservabilityTagConst#SPAN_TAG_WHITELIST}</b>（E-13 收敛）。
     *
     * <p>内容与 E-12 交付时逐项一致（{@code SHARED_TAGS + SPAN_ONLY_TAGS} = 12 项），
     * 因此指标与链路的清单"一处维护"并不会给 Span 多放进任何键——
     * {@code hit_type}/{@code flush_reason} 这类缓存维度仍然只在指标里有。</p>
     */
    public static final List<String> DEFAULT_TAG_WHITELIST = ObservabilityTagConst.SPAN_TAG_WHITELIST;

    /** 总开关，默认关闭 */
    private boolean enabled = false;

    /** 采样器类型：CONSTANT / RATIO */
    private String samplerType = SAMPLER_CONSTANT;

    /** CONSTANT 模式下的采样结果（true=全采样，false=全丢弃） */
    private boolean constantSample = true;

    /** RATIO 模式下的采样比例，取值 [0,1] */
    private double sampleRatio = DEFAULT_SAMPLE_RATIO;

    /** 是否给 Controller 自动生成 Span */
    private boolean autoSpanController = true;

    /** 是否给异步调度任务（TraceTaskScheduler）自动生成 Span */
    private boolean autoSpanScheduler = true;

    /**
     * 是否把 traceId 打进指标标签。
     *
     * <p>默认 false。即使打开，也需要把 {@code traceId} 加入
     * {@code app.base.metrics.tag-whitelist} 才会真正出现在指标里——
     * 这是刻意的双开关设计：traceId 属于高基数标签，指标里出现它等于把 Prometheus 打爆。</p>
     */
    private boolean metricTraceIdTag = false;

    /** Span 标签白名单（不在名单内的标签直接丢弃） */
    private List<String> spanTagWhitelist = new ArrayList<>(DEFAULT_TAG_WHITELIST);

    /** Zipkin 导出配置 */
    private Zipkin zipkin = new Zipkin();

    /**
     * 是否走比例采样。
     *
     * @return true=RATIO
     */
    public boolean ratioSampler() {
        return SAMPLER_RATIO.equalsIgnoreCase(safeSamplerType());
    }

    /**
     * 归一化后的采样器类型（非法值回落 CONSTANT）。
     *
     * @return CONSTANT 或 RATIO
     */
    public String safeSamplerType() {
        if (samplerType == null || samplerType.isBlank()) {
            return SAMPLER_CONSTANT;
        }
        String value = samplerType.trim().toUpperCase();
        if (SAMPLER_RATIO.equals(value)) {
            return SAMPLER_RATIO;
        }
        if (SAMPLER_CONSTANT.equals(value)) {
            return SAMPLER_CONSTANT;
        }
        return SAMPLER_CONSTANT;
    }

    /**
     * 归一化后的采样比例：越界回落默认值（不夹到边界，避免"配错就全采样"）。
     *
     * @return [0,1] 内的比例
     */
    public double safeSampleRatio() {
        if (Double.isNaN(sampleRatio) || sampleRatio < 0D || sampleRatio > 1D) {
            return DEFAULT_SAMPLE_RATIO;
        }
        return sampleRatio;
    }

    /**
     * 标签是否允许写入 Span。
     *
     * @param key 标签键
     * @return true=允许
     */
    public boolean tagAllowed(String key) {
        return ObservabilityTagConst.allowed(spanTagWhitelist, key);
    }

    /**
     * 配置视图（端点输出，不含任何运行时数据）。
     *
     * @return 有序视图
     */
    public java.util.Map<String, Object> view() {
        java.util.Map<String, Object> view = new java.util.LinkedHashMap<>();
        view.put("prefix", PREFIX);
        view.put("enabled", enabled);
        view.put("samplerType", safeSamplerType());
        view.put("constantSample", constantSample);
        view.put("sampleRatio", safeSampleRatio());
        view.put("autoSpanController", autoSpanController);
        view.put("autoSpanScheduler", autoSpanScheduler);
        view.put("metricTraceIdTag", metricTraceIdTag);
        view.put("spanTagWhitelist", spanTagWhitelist == null ? List.of() : List.copyOf(spanTagWhitelist));
        view.put("zipkin", zipkin.view());
        return view;
    }

    /**
     * Zipkin 导出配置。
     */
    @Getter
    @Setter
    public static class Zipkin {

        /** 是否向 Zipkin 上报 */
        private boolean enabled = false;

        /** 上报地址（完整 URL，例如 http://127.0.0.1:9411/api/v2/spans） */
        private String endpoint = "http://127.0.0.1:9411/api/v2/spans";

        /** 单次上报超时（毫秒） */
        private long timeout = 3000L;

        /** 连接超时（毫秒） */
        private long connectTimeout = 2000L;

        /** Zipkin 路径后缀，用于把 host:port 补成完整上报地址 */
        public static final String SPANS_PATH = "/api/v2/spans";

        /**
         * 归一化后的上报地址：允许只配 host:port，自动补 {@code /api/v2/spans}。
         *
         * @return 完整 URL；非法配置返回默认值
         */
        public String safeEndpoint() {
            if (endpoint == null || endpoint.isBlank()) {
                return "http://127.0.0.1:9411" + SPANS_PATH;
            }
            String value = endpoint.trim();
            if (!value.startsWith("http://") && !value.startsWith("https://")) {
                value = "http://" + value;
            }
            if (!value.contains(SPANS_PATH)) {
                if (value.endsWith("/")) {
                    value = value.substring(0, value.length() - 1);
                }
                value = value + SPANS_PATH;
            }
            return value;
        }

        /**
         * 归一化后的超时，限制在 [200, 60000]。
         *
         * @return 毫秒
         */
        public long safeTimeout() {
            return timeout < 200L ? 3000L : Math.min(timeout, 60_000L);
        }

        /**
         * 归一化后的连接超时，限制在 [200, 60000]。
         *
         * @return 毫秒
         */
        public long safeConnectTimeout() {
            return connectTimeout < 200L ? 2000L : Math.min(connectTimeout, 60_000L);
        }

        /**
         * 视图。
         *
         * @return 有序视图
         */
        public java.util.Map<String, Object> view() {
            java.util.Map<String, Object> view = new java.util.LinkedHashMap<>();
            view.put("enabled", enabled);
            view.put("endpoint", safeEndpoint());
            view.put("timeout", safeTimeout());
            view.put("connectTimeout", safeConnectTimeout());
            return view;
        }
    }
}
