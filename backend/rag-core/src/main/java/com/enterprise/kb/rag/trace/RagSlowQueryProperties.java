package com.enterprise.kb.rag.trace;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 【P3-14】慢查询与链路追踪配置（{@code kb.rag.slow.*}）。
 *
 * <p><b>为什么单独建配置节</b>：慢查询口径是"可运维参数"，需要在不重启的前提下按环境调大调小；
 * 与 P3-01 的 {@code kb.rag.trace}（明细日志）分开，避免"想调慢阈值却把日志也关掉"。</p>
 *
 * <p>取值优先级：<b>单知识库阈值（Redis 覆盖） &gt; 本类的 {@code threshold-ms} 全局默认</b>。</p>
 *
 * <p><b>注意</b>：本类只做"标记与内存统计"，不接告警、不做限流降级（P3-14 迭代边界）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.rag.slow")
public class RagSlowQueryProperties {

    /** 总开关：关闭后不判定、不打点、不输出结构化日志（检索行为完全不变） */
    private boolean enabled = true;

    /** 全局慢查询阈值（毫秒）：总耗时严格大于该值判定为慢查询 */
    private long thresholdMs = 1000L;

    /** 慢查询统计接口默认 TopN */
    private int topN = 10;

    /** 结构化日志里 query 的最大保留长度（脱敏：超长只留前 N 个字符） */
    private int queryMaxLength = 200;

    /** 是否输出结构化 JSON 日志（慢查询 INFO，其余 DEBUG） */
    private boolean logEnabled = true;
}
