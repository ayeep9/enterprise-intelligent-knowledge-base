package com.enterprise.kb.vector.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 【P2-29】向量死信批量任务接入异步任务中心的灰度开关，对应 {@code kb.vector.dl.*}。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.vector.dl")
public class VectorDeadLetterAsyncProperties {

    /**
     * 是否把死信批量操作（重试/归档/物理删除）接入统一异步任务中心。
     *
     * <p><b>默认 false</b>：保持原有"任务快照只写 Redis（保留 7 天）"的老链路，
     * 上线后可按需灰度切换；一旦发现问题，把开关改回 false 即可回到老链路（回滚兜底）。</p>
     */
    private boolean useAsyncTaskCenter = false;

    /**
     * 进度镜像轮询间隔（毫秒）：异步任务中心按该间隔读取老任务快照并同步进度。
     *
     * <p>老批量任务本身每 10 条持久化一次快照，因此镜像出来的进度天然是"每 10 条"粒度，
     * 与需求"每 10 条进度上报"一致。</p>
     */
    private long mirrorIntervalMs = 300L;

    /**
     * 镜像任务的最长等待时间（毫秒，默认 30 分钟）：超时则把任务中心记录标记为失败，
     * 避免老任务异常退出后任务记录一直停在 RUNNING（也会被 P2-27 的卡住扫描兜住）。
     */
    private long mirrorTimeoutMs = 1800000L;
}
