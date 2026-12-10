package com.enterprise.kb.rag.intent;

/**
 * 查询分析器抽象。
 *
 * <p>把"这次查询是什么类型"隔离在接口之后，使路由逻辑不绑定具体判定方式：</p>
 * <ul>
 *     <li>当前实现是 {@link RuleBasedQueryAnalyzer}（规则，确定性、零成本、可解释）</li>
 *     <li>阶段7 可新增 LLM 分析器处理规则覆盖不到的模糊表述，并用
 *         {@code kb.rag.analyzer} 配置切换；两者也可以组合成"规则兜底 + LLM 处理歧义"</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
public interface QueryAnalyzer {

    /**
     * 分析查询。
     *
     * @param query 用户查询文本
     * @return 分析结果
     */
    QueryAnalysis analyze(String query);

    /**
     * 分析器名称，用于在响应与日志中标识当前使用的实现。
     *
     * @return 名称
     */
    String analyzerName();
}
