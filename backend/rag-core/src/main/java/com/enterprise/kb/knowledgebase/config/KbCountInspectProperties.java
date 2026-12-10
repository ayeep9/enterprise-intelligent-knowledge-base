package com.enterprise.kb.knowledgebase.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 【P2-09】知识库计数巡检配置，对应 {@code kb.count-inspect.*}。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.count-inspect")
public class KbCountInspectProperties {

    /** 总开关：关闭后定时巡检不执行（手动触发同样被拒） */
    private boolean enabled = true;

    /** 巡检 cron 表达式（默认每日 03:00，低峰期） */
    private String cron = "0 0 3 * * ?";

    /** 每批处理的知识库数量 */
    private int batchSize = 200;

    /** 批次之间的间隔（毫秒）：降低数据库压力 */
    private long batchSleepMs = 200L;

    /** 偏差阈值：偏差绝对值 &gt; 该值才算异常（0 = 任何偏差都记录） */
    private long deviationThreshold = 0L;

    /** 告警开关：关闭后只写异常记录，不输出告警日志/推送 */
    private boolean alertEnabled = true;

    /** 巡检锁有效期（秒）：进程异常退出后由 TTL 自动释放 */
    private long lockTtlSeconds = 1800L;

    /** 任务日志最多保留行数 */
    private int logLimit = 200;

    /**
     * 告警 webhook 地址（预留扩展点）：为空时只输出告警日志。
     * 配置后会把偏差明细以 JSON 推送到该地址。
     */
    private String webhookUrl = "";
}
