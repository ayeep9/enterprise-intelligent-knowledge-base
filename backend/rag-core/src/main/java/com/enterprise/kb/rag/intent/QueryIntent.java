package com.enterprise.kb.rag.intent;

/**
 * 查询意图分类。
 *
 * <p>路由的核心问题只有一个：<b>这次查询能不能用"一次检索"回答</b>。
 * 能，就走简单路径（混合检索 + 重排），又快又便宜；
 * 不能（要对比、要汇总、要多跳推理），才动用更重的编排能力。</p>
 *
 * <p>分两类的意义不在于分类本身，而在于<b>成本与延迟的分层</b>：
 * 绝大多数企业知识库问题是"某条规定是什么"，用 Agent 去处理它们
 * 既慢又贵还更容易出错。</p>
 *
 * @author 企业智能知识库项目组
 */
public enum QueryIntent {

    /** 简单检索型：单次检索即可回答（"年假有几天"） */
    SIMPLE_RETRIEVAL("简单检索"),

    /** 复合任务型：需要多步处理或多工具协作（"对比 A 和 B 的差异并汇总"） */
    COMPLEX_TASK("复合任务");

    private final String description;

    QueryIntent(String description) {
        this.description = description;
    }

    /**
     * 中文描述。
     *
     * @return 描述文本
     */
    public String getDescription() {
        return description;
    }
}
