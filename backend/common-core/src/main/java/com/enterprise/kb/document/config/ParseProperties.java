package com.enterprise.kb.document.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 文档解析线程池配置，对应 {@code kb.parse.*}。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.parse")
public class ParseProperties {

    /**
     * 核心线程数。解析是 CPU（PDF/Office 解析）与 IO（读取对象存储）混合型任务，
     * 且单任务内存占用较高（Tika 会加载完整文档模型），因此不宜开大。
     */
    private int corePoolSize = 2;

    /** 最大线程数 */
    private int maxPoolSize = 4;

    /** 有界队列容量，用于限制积压任务数量 */
    private int queueCapacity = 50;

    /** 应用关闭时等待在途解析任务完成的秒数 */
    private int awaitTerminationSeconds = 30;
}
