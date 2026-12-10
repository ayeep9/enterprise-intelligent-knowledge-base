package com.enterprise.kb.rag.truncate;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * 【P3-05】知识库级裁剪配置（存 Redis，<b>不新增数据库表</b>）。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RagTruncateConfig {

    /** 该知识库是否启用裁剪（全局关闭时不生效） */
    private boolean enabled;

    /** 覆盖全局的上下文 token 上限（0=用全局） */
    private int maxContextTokens;

    /** 覆盖全局的优先级策略（空=用全局） */
    private String strategy;
}
