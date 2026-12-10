package com.enterprise.kb.vector.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 【P2-10】向量死信批量操作配置，对应 {@code kb.vector.dl.batch.*}。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.vector.dl.batch")
public class VectorDeadLetterBatchProperties {

    /** 单次批量操作最大条数（防止一次性提交上万条压垮服务） */
    private int maxSize = 50;

    /** 批量任务在 Redis 中的保留天数 */
    private int taskTtlDays = 7;

    /** 任务明细最多保留条数（防止任务 JSON 过大） */
    private int resultLimit = 200;
}
