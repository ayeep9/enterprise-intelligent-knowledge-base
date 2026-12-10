package com.enterprise.kb.cache.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 【P6-04 任务 5.1】检索缓存全局开关配置，对应 {@code app.rag.retrieval.cache-switch.*}。
 *
 * <p><b>为什么需要"总开关"而不只是"降级"</b>：P6-03 已经做到"缓存自身异常不阻断检索"，
 * 但那只覆盖"单次读写失败"。实机出现过一类问题：缓存指纹计算依赖多张表的版本号，
 * 当这些表在批量导入期间频繁变动时，缓存命中率接近 0 却仍要付每次指纹查询的成本——
 * 此时正确的动作是"临时整体关掉缓存"，而不是继续逐次降级。</p>
 *
 * <p><b>为什么默认开启</b>：存量行为不变；关闭是运维动作，必须显式操作并留审计。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "app.rag.retrieval.cache-switch")
public class RetrievalCacheSwitchProperties {

    /** 启动时缓存是否启用；运行期可通过管理员接口覆盖（不持久化，重启回到此值） */
    private boolean enabled = true;
}
