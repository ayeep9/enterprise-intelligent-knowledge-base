package com.enterprise.kb.rag.circuit;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * 【P3-06】知识库级熔断重试配置（存 Redis，<b>不新增数据库表</b>）。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RagCircuitConfig {

    /** 该知识库是否启用熔断重试（全局关闭时不生效） */
    private boolean enabled;

    /** 最大重试次数（-1=用全局默认） */
    private int maxRetries;

    /** 滑动窗口大小（0=用全局默认） */
    private int windowSize;

    /** 失败率阈值（0=用全局默认） */
    private double failureRateThreshold;

    /** 冷却时长（0=用全局默认） */
    private long cooldownMs;
}
