package com.enterprise.kb.async.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 【P2-26】异步任务中心配置，对应 {@code kb.async-task.*}。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.async-task")
public class AsyncTaskProperties {

    /**
     * 历史任务保留天数（默认 30）：创建时间早于"现在 - 保留天数"的任务记录会被定时清理。
     */
    private int expireDays = 30;

    /**
     * 过期清理定时表达式（默认每天凌晨 2:30，避开凌晨 2:00 的快照清理）。
     */
    private String cleanCron = "0 30 2 * * ?";

    /**
     * 是否启用过期清理（关闭后仅停止定时清理，不影响任务功能本身）。
     */
    private boolean cleanEnabled = true;

    /**
     * 单次清理最多删除多少行（分批，避免长事务）。
     */
    private int cleanBatchSize = 500;

    /**
     * 清理锁有效期（毫秒）：Redis SET NX PX，多实例互斥，崩溃后自动过期。
     */
    private long lockTtl = 300000L;

    /**
     * 生效的保留天数（至少 1 天，避免配置成 0 把正在跑的任务也清掉）。
     *
     * @return 天数
     */
    public int effectiveExpireDays() {
        return Math.max(1, expireDays);
    }
}
