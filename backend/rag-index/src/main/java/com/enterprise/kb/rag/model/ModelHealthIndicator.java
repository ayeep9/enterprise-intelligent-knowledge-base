package com.enterprise.kb.rag.model;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 【P4-08】模型健康指标（挂在 {@code modelComponents} 分组下）。
 *
 * <p>与 DB / Milvus 的健康项对齐：{@code /actuator/health} 里多一个 {@code modelComponents}，
 * 内部逐个模型给 {@code UP/DEGRADED/DOWN} 与原因。</p>
 *
 * <p><b>不把"降级"判成 DOWN</b>：DEGRADED 表示"能用但效果打折"（例如 Ollama 用向量近似重排），
 * 判 DOWN 会让编排层以为整个检索不可用。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component("modelComponents")
public class ModelHealthIndicator implements HealthIndicator {

    private final ModelClientFactory factory;

    private final RagModelProperties properties;

    /**
     * 【P5-01】维度一致性探针（可选：纯模型单测上下文里没有 Milvus，探针不装配）。
     */
    @Autowired(required = false)
    private ModelVectorDimensionProbe dimensionProbe;

    public ModelHealthIndicator(ModelClientFactory factory, RagModelProperties properties) {
        this.factory = factory;
        this.properties = properties;
    }

    @Override
    public Health health() {
        try {
            List<ModelHealth> healths = factory.healthAll();
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("embeddingProvider", properties.normalizedEmbeddingProvider());
            details.put("rerankProvider", properties.normalizedRerankProvider());
            boolean degraded = false;
            boolean down = false;
            for (ModelHealth health : healths) {
                details.put(health.provider() + ":" + health.model(), health.toMap());
                degraded |= health.status() == ModelHealthStatus.DEGRADED;
                down |= health.status() == ModelHealthStatus.DOWN;
            }
            // 【P5-01】维度错配只降级不判死：向量路不可用时 BM25 仍能出结果
            ModelVectorDimensionProbe.Check dimensionCheck = dimensionCheck();
            if (dimensionCheck != null) {
                details.put("vectorDimension", dimensionCheck.toMap());
                degraded |= dimensionCheck.degraded();
            }
            details.put("allowFallback", properties.isAllowFallback());
            Health.Builder builder = down ? Health.down() : (degraded ? Health.status("DEGRADED") : Health.up());
            return builder.withDetails(details).build();
        } catch (RuntimeException e) {
            log.warn("【P4-08】模型健康检查异常 | 原因={}", e.getMessage());
            return Health.down().withDetail("error", e.getMessage()).build();
        }
    }

    /** 探针结果；探针缺失或自身异常都不影响模型健康项本身 */
    private ModelVectorDimensionProbe.Check dimensionCheck() {
        if (dimensionProbe == null) {
            return null;
        }
        try {
            return dimensionProbe.check();
        } catch (RuntimeException e) {
            log.warn("【P5-01】维度探测读取失败，健康项跳过该部分 | 原因={}", e.toString());
            return null;
        }
    }
}
