package com.enterprise.kb.async.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 【P2-27】站内消息配置，对应 {@code kb.async-message.*}。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.async-message")
public class AsyncMessageProperties {

    /**
     * 消息保留天数（默认 90）：创建时间早于"现在 - 保留天数"的消息会被定时清理。
     */
    private int expireDays = 90;

    /**
     * 过期清理定时表达式（默认每天 03:00）。
     */
    private String cleanCron = "0 0 3 * * ?";

    /**
     * 是否启用过期清理。
     */
    private boolean cleanEnabled = true;

    /**
     * 单批删除条数（分批避免长事务）。
     */
    private int cleanBatchSize = 500;

    /**
     * 清理锁有效期（毫秒）：Redis SET NX PX，多实例互斥。
     */
    private long lockTtl = 300000L;

    /**
     * 生效保留天数（至少 1 天）。
     *
     * @return 天数
     */
    public int effectiveExpireDays() {
        return Math.max(1, expireDays);
    }
}
