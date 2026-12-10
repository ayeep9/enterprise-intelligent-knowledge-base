package com.enterprise.kb.rag.rerank;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * 【P3-03】知识库维度的重排配置（存 Redis，<b>不新增数据库表</b>）。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RagRerankConfig {

    /** 该知识库是否启用重排（全局开关关闭时该值不生效） */
    private boolean enabled;

    /** 重排后保留条数（配置为 0 时取全局 topN） */
    private int topN;
}
