package com.enterprise.kb.common.tracing;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 【E-12】链路追踪运维端点：{@code /actuator/tracing-meta}。
 *
 * <p>只输出<b>元信息与运行时计数</b>（开关、采样、Zipkin、标签白名单、Span 计数），
 * 不输出任何真实链路数据，因此即使暴露给运维也不会泄露业务内容。</p>
 *
 * <p><b>默认不暴露</b>：需要显式把 {@code tracing-meta} 加入
 * {@code management.endpoints.web.exposure.include}；访问控制沿用 E-07 的
 * {@code ActuatorAccessFilter}（token / IP 白名单），限流沿用 E-09 的 OPERATE 分组。</p>
 *
 * <p><b>fail-open</b>：内部异常一律返回 {@code status=degraded}，绝不把异常抛给 Actuator，
 * 避免一个观测端点拖坏整个 {@code /actuator} 家族。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@Endpoint(id = TracingMetaEndpoint.ID)
@RequiredArgsConstructor
public class TracingMetaEndpoint {

    /** 端点 id */
    public static final String ID = "tracing-meta";

    private final TracingProperties properties;

    private final SpanHelper spanHelper;

    /**
     * 运行中的采样器（E-13，可选注入）。
     *
     * <p>用字段注入而不是构造器参数：存量 {@code TracingMetaEndpointTest} 是按两参 new 出来的，
     * 改签名等于强制改存量测试。</p>
     */
    @Autowired(required = false)
    private DynamicSampler dynamicSampler;

    /**
     * 读取追踪元信息与计数。
     *
     * @return 有序视图
     */
    @ReadOperation
    public Map<String, Object> metadata() {
        Map<String, Object> view = new LinkedHashMap<>();
        try {
            view.put("status", "success");
            view.put("enabled", properties.isEnabled());
            view.put("config", properties.view());
            view.put("spanTagWhitelist", spanHelper.tagWhitelist());
            // E-13：这里看的是"运行时真正在用的采样状态"，不是配置文件里的值——
            // Nacos 推送后若热刷新没生效，config 与 sampler 会明显不一致，一眼能看出来。
            view.put("sampler", dynamicSampler == null ? null : dynamicSampler.view());
            view.put("runtime", spanHelper.stats());
        } catch (RuntimeException ex) {
            log.warn("{}追踪元信息读取失败，已降级 | reason={}", SpanHelper.LOG_TAG, ex.getMessage());
            view.clear();
            view.put("status", "degraded");
            view.put("message", ex.getMessage());
        }
        return view;
    }

    /**
     * 清零 Span 统计（不动配置，也不影响进行中的 Span）。
     *
     * @return 操作结果
     */
    @WriteOperation
    public Map<String, Object> reset() {
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            spanHelper.resetStatistics();
            result.put("status", "success");
            result.put("reason", "manual");
            result.put("runtime", spanHelper.stats());
            log.info("{}Span 统计已人工清零 | traceId={}", SpanHelper.LOG_TAG, spanHelper.currentTraceId());
        } catch (RuntimeException ex) {
            result.put("status", "failed");
            result.put("message", ex.getMessage());
        }
        return result;
    }
}
