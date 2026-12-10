package com.enterprise.kb.common.tracing;

import brave.Tracing;
import brave.propagation.ThreadLocalCurrentTraceContext;
import brave.sampler.Sampler;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.brave.bridge.BraveCurrentTraceContext;
import io.micrometer.tracing.brave.bridge.BraveTracer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import zipkin2.reporter.Sender;
import zipkin2.reporter.brave.AsyncZipkinSpanHandler;
import zipkin2.reporter.urlconnection.URLConnectionSender;

import java.io.Closeable;

/**
 * 【E-12】链路追踪装配（仅在 {@code app.base.tracing.enabled=true} 时生效）。
 *
 * <p><b>为什么自己装配而不是用 Boot 的 tracing 自动配置</b>：
 * Boot 的 {@code management.tracing.enabled} 一开就全链路生效，无法做到"默认关闭且关闭时零 Bean"。
 * 项目要求"关闭时与 E-02 逐字一致"，因此 base 配置里显式关掉 Boot 自动配置
 * （{@code management.tracing.enabled: false}），由本类在业务开关打开时手工创建
 * {@link Tracing}（Brave）+ {@link Tracer}（Micrometer 桥）。</p>
 *
 * <p><b>traceId 格式兼容</b>：启用 {@code traceId128Bit(true)}，Brave 生成 32 位十六进制 traceId，
 * 与 E-02 的"32 位无横线 UUID"长度、字符集一致；MDC 键仍是 {@code traceId}/{@code spanId}
 * （由 {@code MDCScopeDecorator} 写入），所以 E-10 结构化日志的 16 字段契约无需任何修改。</p>
 *
 * <p><b>导出与降级</b>：Zipkin 上报器创建失败（地址非法、类缺失等）只 WARN，改为只采集不导出，
 * 绝不让追踪配置问题拖死应用启动。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Configuration
@ConditionalOnProperty(prefix = TracingProperties.PREFIX, name = "enabled", havingValue = "true")
public class TracingAutoConfiguration {

    /**
     * Brave 的 Tracing 实例（Span 工厂 + 采样 + 上报）。
     *
     * @param properties 追踪配置
     * @return Tracing 实例
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    public Tracing braveTracing(TracingProperties properties, DynamicSampler dynamicSampler) {
        try {
            ThreadLocalCurrentTraceContext currentTraceContext = ThreadLocalCurrentTraceContext.newBuilder()
                    .addScopeDecorator(brave.context.slf4j.MDCScopeDecorator.get())
                    .build();
            // 采样交给 DynamicSampler：它按当前配置实时决策，Nacos 改比率后新 Span 立即生效，
            // 不需要重建 Tracing（重建会让在飞 Span 挂到旧实例上，出现同请求两个 traceId）。
            dynamicSampler.apply(properties, "startup");
            Tracing.Builder builder = Tracing.newBuilder()
                    .localServiceName(serviceName())
                    .sampler(dynamicSampler)
                    .currentTraceContext(currentTraceContext)
                    .traceId128Bit(true)
                    .supportsJoin(false);
            // 用 Brave 原生的 MutableSpan 编码器上报，避免额外引入 zipkin 模型包（zipkin2.Span）。
            AsyncZipkinSpanHandler spanHandler = handlerOf(properties);
            if (spanHandler != null) {
                builder.addSpanHandler(spanHandler);
            }
            Tracing tracing = builder.build();
            log.info("{}链路追踪已启用 | sampler={} | ratio={} | zipkin={} | endpoint={}",
                    SpanHelper.LOG_TAG, properties.safeSamplerType(),
                    properties.ratioSampler() ? properties.safeSampleRatio()
                            : (properties.isConstantSample() ? 1.0 : 0.0),
                    properties.getZipkin().isEnabled(), properties.getZipkin().safeEndpoint());
            return tracing;
        } catch (RuntimeException ex) {
            // 初始化兜底：Brave / 上报器任何一环炸了都只降级，不让追踪配置问题拖死应用启动。
            log.warn("{}链路追踪初始化失败，已降级为「不采样、不上报」（业务不受影响） | reason={}",
                    SpanHelper.LOG_TAG, ex.getMessage());
            dynamicSampler.apply(null, "startup-degraded");
            return degradedTracing();
        }
    }

    /**
     * 降级用的最小 Tracing：只保证 {@code brave.Tracer} 能拿到实例，永不采样、永不上报。
     *
     * @return 最小可用 Tracing
     */
    Tracing degradedTracing() {
        try {
            return Tracing.newBuilder()
                    .localServiceName(serviceName())
                    .sampler(Sampler.NEVER_SAMPLE)
                    .traceId128Bit(true)
                    .supportsJoin(false)
                    .build();
        } catch (RuntimeException ex) {
            log.warn("{}降级 Tracing 创建也失败 | reason={}", SpanHelper.LOG_TAG, ex.getMessage());
            throw ex;
        }
    }

    /**
     * Brave 原生 Tracer。
     *
     * @param tracing Brave Tracing
     * @return Brave Tracer
     */
    @Bean
    @ConditionalOnMissingBean
    public brave.Tracer braveTracer(Tracing tracing) {
        return tracing.tracer();
    }

    /**
     * Micrometer Tracer（桥接 Brave），同时把静态桥装配上。
     *
     * @param braveTracer Brave Tracer
     * @param tracing     Brave Tracing
     * @param properties  追踪配置
     * @return Micrometer Tracer
     */
    @Bean
    @ConditionalOnMissingBean(Tracer.class)
    public Tracer micrometerTracer(brave.Tracer braveTracer, Tracing tracing, TracingProperties properties) {
        BraveTracer tracer = new BraveTracer(braveTracer,
                new BraveCurrentTraceContext(tracing.currentTraceContext()));
        TracingBridge.install(tracer, properties.isAutoSpanScheduler());
        log.info("{}跨线程 Span 传播已装配 | schedulerSpan={}", SpanHelper.LOG_TAG, properties.isAutoSpanScheduler());
        return tracer;
    }

    /**
     * 容器关闭时卸载静态桥，避免测试上下文之间互相污染。
     *
     * @return 卸载钩子
     */
    @Bean
    public Closeable tracingBridgeCleanup() {
        return TracingBridge::uninstall;
    }

    private AsyncZipkinSpanHandler handlerOf(TracingProperties properties) {
        TracingProperties.Zipkin zipkin = properties.getZipkin();
        if (!zipkin.isEnabled()) {
            return null;
        }
        try {
            Sender sender = URLConnectionSender.newBuilder()
                    .endpoint(zipkin.safeEndpoint())
                    .connectTimeout((int) zipkin.safeConnectTimeout())
                    .readTimeout((int) zipkin.safeTimeout())
                    .build();
            // 把发送器包一层：导出失败时计 app.base.tracing.reporter.failed{reason=...}，
            // 否则链路断了只能去翻 reporter 线程的框架日志，大盘完全看不见。
            AsyncZipkinSpanHandler reporter =
                    AsyncZipkinSpanHandler.newBuilder(new ReporterFailureSender(sender)).build();
            log.info("{}Zipkin 上报器已创建 | endpoint={} | connectTimeout={}ms | readTimeout={}ms",
                    SpanHelper.LOG_TAG, zipkin.safeEndpoint(),
                    zipkin.safeConnectTimeout(), zipkin.safeTimeout());
            return reporter;
        } catch (RuntimeException ex) {
            log.warn("{}Zipkin 上报器创建失败，已降级为只采集不导出 | endpoint={} | reason={}",
                    SpanHelper.LOG_TAG, zipkin.safeEndpoint(), ex.getMessage());
            return null;
        }
    }

    private String serviceName() {
        return "kb-backend";
    }
}
