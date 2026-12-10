package com.enterprise.kb.rag.rewrite;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * 【P3-04】知识库级改写配置（存 Redis，<b>不新增数据库表</b>）。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RagRewriteConfig {

    /** 该知识库是否启用查询改写（全局关闭时不生效） */
    private boolean enabled;

    /** 策略：simple / multi / decompose */
    private String strategy;

    /** 子查询数量上限（0=用全局默认） */
    private int maxSubQueries;
}
