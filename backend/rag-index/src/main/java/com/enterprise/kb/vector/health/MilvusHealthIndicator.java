package com.enterprise.kb.vector.health;

import com.enterprise.kb.vector.config.MilvusClientProvider;
import io.milvus.client.MilvusServiceClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

/**
 * 【P4-02】Milvus 连接健康指示器。
 *
 * <p><b>它回答的问题和"依赖预检"不一样</b>：E-06 的启动预检只回答"启动那一刻能不能连"，
 * 而向量库可能在启动后任意时刻断连（容器重启、网络抖动、地址变更）。
 * 这里每次健康检查都问一遍"客户端现在可用吗"，因此能反映<b>运行时</b>状态。</p>
 *
 * <p><b>为什么这里会触发懒初始化</b>：这正是 P4-02 想要的行为——健康探测是最自然的
 * "首次使用"时机。应用带着"Milvus 还没起来"启动后，第一次探活就会去建连；
 * 建连成功即恢复，失败则保持 DOWN 并带上原因，不需要人工重启。</p>
 *
 * <p><b>为什么不在这里做真实 RPC</b>：懒初始化的建连过程本身已经做了一次
 * {@code hasCollection} 校验（见 {@link MilvusClientProvider}），
 * 再叠加一次 RPC 会让高频探活变成向量库的额外负载。这里只读取
 * "当前是否已成功建连 + 最近一次失败原因"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component("milvusHealthIndicator")
@RequiredArgsConstructor
public class MilvusHealthIndicator implements HealthIndicator {

    private final MilvusClientProvider milvusClientProvider;

    /**
     * 健康状态：已建连为 UP，未就绪为 DOWN。
     *
     * <p>DOWN 的语义要谨慎理解：它表示"向量检索不可用"，<b>不</b>代表整个应用不可用——
     * 检索链路会自动降级到关键词路（{@code AUTO} 策略下）。
     * 因此 /actuator/health 的整体状态变 DOWN 是刻意的：让人一眼看到"降级中"，
     * 而不是等用户反馈"怎么只搜到一半"。</p>
     *
     * @return 健康状态
     */
    @Override
    public Health health() {
        MilvusServiceClient client = milvusClientProvider.getIfAvailable();
        if (client != null) {
            return Health.up()
                    .withDetail("collection", milvusClientProvider.stats().get("collection"))
                    .withDetail("target", milvusClientProvider.stats().get("host"))
                    .withDetail("lazyInit", "ready")
                    .build();
        }
        try {
            return Health.down()
                    .withDetail("lazyInit", "unavailable")
                    .withDetail("reason", milvusClientProvider.stats().get("lastError"))
                    .withDetail("cooldownRemainingMs", milvusClientProvider.stats().get("cooldownRemainingMs"))
                    .withDetail("degradation", "向量检索已降级为关键词检索（AUTO 策略）")
                    .build();
        } catch (RuntimeException ex) {
            // 健康检查自身绝不允许抛异常：一个组件的排障信息不该让整个探活 500
            log.warn("【P4-02】Milvus 健康检查异常 | 原因={}", ex.getMessage());
            return Health.down().withDetail("reason", ex.getMessage()).build();
        }
    }
}
