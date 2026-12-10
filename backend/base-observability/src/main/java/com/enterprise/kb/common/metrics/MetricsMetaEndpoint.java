package com.enterprise.kb.common.metrics;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 【E-11】指标元信息只读端点。
 *
 * <p>与 E-07 的 {@code env-precheck}、E-10 的 {@code struct-log} 保持<b>同一权限模型</b>：
 * 默认不加入 {@code management.endpoints.web.exposure.include}，需要时显式开启；
 * 开启后仍受 {@code ActuatorAccessFilter} 的访问模式约束（TOKEN / TOKEN_AND_IP）。</p>
 *
 * <p><b>只输出元数据</b>：指标名、类型、允许标签、是否废弃、是否高基数。
 * <b>不输出实时数值</b>——数值请走 {@code /actuator/prometheus}，
 * 否则本端点会变成一条绕过 Prometheus 抓取端点的旁路。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@Endpoint(id = MetricsMetaEndpoint.ID)
@RequiredArgsConstructor
public class MetricsMetaEndpoint {

    /** 端点 ID */
    public static final String ID = "metrics-meta";

    private final MetricsProperties properties;

    private final LegacyMetricsCompat legacyMetricsCompat;

    /**
     * 指标元信息快照。
     *
     * <p>失败也返回结构化结果（fail-open），运维排查时不至于因为端点异常而无从下手。</p>
     *
     * @return 元信息
     */
    @ReadOperation
    public Map<String, Object> metadata() {
        Map<String, Object> view = new LinkedHashMap<>();
        try {
            if (properties != null && properties.isOn()) {
                legacyMetricsCompat.registerKnownMetrics();
            }
            view.putAll(MetricsRegistry.snapshot());
            view.put("status", "success");
            view.put("naming", Map.of(
                    "prefix", MetricsNaming.PREFIX,
                    "counterSuffix", MetricsNaming.SUFFIX_COUNTER,
                    "timerSuffix", MetricsNaming.SUFFIX_TIMER,
                    "gaugeSuffix", MetricsNaming.SUFFIX_GAUGE));
        } catch (RuntimeException ex) {
            log.warn("【E-11 METRICS】元信息端点异常（已降级返回） | 原因={}", ex.getMessage());
            view.put("status", "degraded");
            view.put("message", "指标元信息读取失败：" + ex.getMessage());
        }
        return view;
    }
}
