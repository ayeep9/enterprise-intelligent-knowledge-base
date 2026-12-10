package com.enterprise.kb.vector.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 【P2-11】向量死信自动清理配置，对应 {@code kb.vector.dl.clean.*}。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.vector.dl.clean")
public class VectorDeadLetterCleanProperties {

    /** 总开关：关闭后定时清理不执行，手动触发也被拒绝 */
    private boolean enabled = true;

    /** 清理 cron（默认每日 03:30 低峰期，晚于计数巡检） */
    private String cron = "0 30 3 * * ?";

    /** 成功死信（status=1）保留天数：超过则物理删除 */
    private int successRetainDays = 7;

    /** 归档死信（status=2）保留天数：超过则物理删除 */
    private int archivedRetainDays = 30;

    /** 失败/归档死信始终保留的最近条数（超出部分按时间旧优先清理） */
    private int failedKeepCount = 200;

    /** 单次清理最大删除行数（防止误删大量数据） */
    private int maxRowsPerRun = 1000;

    /** 每批删除行数 */
    private int batchSize = 200;

    /** 批次之间的间隔（毫秒） */
    private long batchSleepMs = 200L;

    /** 清理锁有效期（秒） */
    private long lockTtlSeconds = 1800L;
}
