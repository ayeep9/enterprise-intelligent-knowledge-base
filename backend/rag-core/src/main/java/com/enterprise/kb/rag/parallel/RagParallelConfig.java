package com.enterprise.kb.rag.parallel;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * 【P3-07】知识库级并行检索配置（存 Redis，<b>不新增数据库表</b>）。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RagParallelConfig {

    /** 该知识库是否参与并行检索（false = 多库查询时该库串行执行） */
    private boolean enabled;

    /** 知识库优先级序号（separate 策略使用，越小越靠前） */
    private int priority;
}
