package com.enterprise.kb;

import com.enterprise.kb.rag.caching.layer.RagCacheLayerProperties;
import com.enterprise.kb.rag.caching.layer.index.RagCacheKbIndexProperties;
import com.enterprise.kb.rag.caching.layer.RagCacheReadRepairProperties;
import com.enterprise.kb.rag.caching.layer.pubsub.RagCachePubSubProperties;
import com.enterprise.kb.rag.caching.layer.warmup.RagCacheWarmupProperties;
import com.enterprise.kb.rag.caching.layer.warmup.cluster.RagCacheWarmupClusterProperties;
import com.enterprise.kb.rag.caching.layer.warmup.cluster.RagWarmupReportPurgeProperties;
import com.enterprise.kb.rag.caching.layer.warmup.cluster.WarmupReportReconcileProperties;
import com.enterprise.kb.rag.redis.RagBatchFallbackParallelProperties;
import com.enterprise.kb.rag.redis.RagL2WriteBatchProperties;
import com.enterprise.kb.rag.redis.RagRedisBatchCircuitProperties;
import com.enterprise.kb.rag.redis.RagRedisBatchProperties;
import com.enterprise.kb.rag.redis.RagRedisTimeoutProperties;
import com.enterprise.kb.rag.redis.RagRedisWriteProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import com.enterprise.kb.migration.SchemaMigrationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 企业智能知识库系统启动类。
 *
 * <p>本系统为 Spring Boot 3 单体应用，内部按业务领域划分包结构
 * （document / vector / rag / agent / chat / rbac 等），
 * 领域边界由 ArchUnit 测试约束，禁止跨领域直接访问 Mapper。</p>
 *
 * <p>{@code @EnableScheduling}：开启定时任务，目前仅用于文档解析看门狗
 * （{@code DocumentParseRecoveryService#watchStuckDocuments}）补偿崩溃遗留的
 * 「解析中」孤儿文档；全仓没有其它定时任务，开启后无额外副作用。</p>
 *
 * <p>【P3-20】{@code @EnableConfigurationProperties(RagCacheLayerProperties.class)}：
 * 分层缓存配置类刻意<b>不加</b> {@code @Component}，改由这里显式注册——
 * 避免"组件扫描"与"配置属性注册"两条路径同时生效时，{@code @RefreshScope} 代理被二次包裹，
 * 导致刷新后拿到旧代理（P3-18 踩过类似问题）。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties({SchemaMigrationProperties.class, RagCacheLayerProperties.class, RagRedisTimeoutProperties.class,
        RagRedisBatchProperties.class,
        RagRedisWriteProperties.class, RagRedisBatchCircuitProperties.class,
        RagBatchFallbackParallelProperties.class,
        RagL2WriteBatchProperties.class, RagCacheReadRepairProperties.class, RagCachePubSubProperties.class,
        RagCacheKbIndexProperties.class, RagCacheWarmupProperties.class,
        RagCacheWarmupClusterProperties.class, RagWarmupReportPurgeProperties.class, WarmupReportReconcileProperties.class,
        com.enterprise.kb.common.doc.DocProperties.class,
        com.enterprise.kb.common.env.EnvironmentHealthCheckProperties.class,
        com.enterprise.kb.common.actuator.ActuatorProperties.class,
        com.enterprise.kb.common.baserate.BaseRateLimitProperties.class,
        com.enterprise.kb.common.log.StructLogProperties.class,
        com.enterprise.kb.common.metrics.MetricsProperties.class,
        com.enterprise.kb.common.tracing.TracingProperties.class,
        com.enterprise.kb.rag.retrieval.RetrievalProperties.class,
        com.enterprise.kb.rag.history.RetrievalHistoryProperties.class})
public class KnowledgeBaseApplication {

    public static void main(String[] args) {
        SpringApplication.run(KnowledgeBaseApplication.class, args);
    }
}
