package com.enterprise.kb.rag.intent;

import java.util.List;

/**
 * 查询分析结果。
 *
 * <p>除分类本身外，还带上<b>判定理由</b>与<b>复杂度和分</b>：
 * 路由是"看不见的决策"，一旦结果不符合预期，用户只会觉得"系统变笨了"。
 * 把理由返回出来，排查与调参才有依据——这也是为什么响应里会带 {@code reasons}。</p>
 *
 * @param intent        意图分类
 * @param confidence    置信度 [0,1]
 * @param complexityScore 复杂度分数（规则模式下是加权信号之和）
 * @param reasons       判定理由（人类可读）
 * @param subQueries    子查询（复合任务时可能有，简单查询为空）
 * @param analyzer      使用的分析器名称，便于区分规则/LLM
 * @author 企业智能知识库项目组
 */
public record QueryAnalysis(QueryIntent intent,
                            double confidence,
                            int complexityScore,
                            List<String> reasons,
                            List<String> subQueries,
                            String analyzer) {

    /**
     * 是否为复合任务。
     *
     * @return true 表示复合任务
     */
    public boolean isComplex() {
        return intent == QueryIntent.COMPLEX_TASK;
    }
}
