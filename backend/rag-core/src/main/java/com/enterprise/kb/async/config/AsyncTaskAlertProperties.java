package com.enterprise.kb.async.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 【P2-27】异步任务告警配置，对应 {@code kb.async-task.alert.*}。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.async-task.alert")
public class AsyncTaskAlertProperties {

    /**
     * 任务"疑似卡住"的判定阈值（分钟，默认 60）：
     * 状态仍为 RUNNING 且创建时间早于 {@code now - stuck-minutes} 的任务会被扫描出来并给创建人发告警消息。
     *
     * <p>口径说明：判定基于<b>创建时间</b>（任务表没有 update_time 列，且本次约束不允许改任务表），
     * 因此一个真正跑了很久但仍在推进的任务也会被提醒一次——
     * 这是有意为之：超过阈值仍未结束本身就值得关注；同一任务只会提醒一次（消息按标题去重）。</p>
     */
    private int stuckMinutes = 60;

    /**
     * 卡住扫描定时表达式（默认每 10 分钟一次）。
     */
    private String stuckCron = "0 */10 * * * ?";

    /**
     * 是否启用卡住扫描。
     */
    private boolean stuckEnabled = true;

    /**
     * 卡住扫描单次最多处理多少个任务（防止一次扫描发出大量消息）。
     */
    private int stuckScanLimit = 200;

    /**
     * 生效阈值（至少 1 分钟，避免配置成 0 把所有运行中任务都判为卡住）。
     *
     * @return 分钟数
     */
    public int effectiveStuckMinutes() {
        return Math.max(1, stuckMinutes);
    }
}
