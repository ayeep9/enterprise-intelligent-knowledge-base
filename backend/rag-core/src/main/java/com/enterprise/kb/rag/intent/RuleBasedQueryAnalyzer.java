package com.enterprise.kb.rag.intent;

import com.enterprise.kb.rag.config.RagProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 基于规则的查询分析器（默认实现）。
 *
 * <p><b>为什么路由先用规则而不是直接上大模型</b>：</p>
 * <ol>
 *     <li><b>成本与延迟</b>：路由发生在每次查询的最前面，用一次 LLM 调用换一个二分类，
 *         等于给所有查询（包括绝大多数简单查询）都加上几百毫秒与一次计费；</li>
 *     <li><b>可解释性</b>：规则能明确说出"因为命中了『对比』所以判为复合任务"，
 *         而 LLM 的分类理由往往是事后编的，调参时无从下手；</li>
 *     <li><b>确定性</b>：同样的查询永远得到同样的路由结果，测试可写、问题可复现。</li>
 * </ol>
 *
 * <p>规则的天花板是"表述超出词表"，因此保留 {@link QueryAnalyzer} 抽象：
 * 阶段7 可以接入 LLM 分析器，或组合成"规则兜底 + LLM 处理歧义"。</p>
 *
 * <p><b>判分方式</b>：把特征按<b>理由分组</b>累加，同组内取最大权重而不是简单相加。
 * 否则"对比"与"比较"同时出现会把分数翻倍，让同义表述比单一表述更容易被判为复合任务——
 * 这是没有意义的偏差。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RuleBasedQueryAnalyzer implements QueryAnalyzer {

    /** 超过该长度视为"可能包含多个诉求" */
    private static final int LONG_QUERY_LENGTH = 40;

    /** 完整子串匹配时才计数的星号长度下限 */
    private static final int MULTI_QUESTION_COUNT = 2;

    /**
     * 复杂度信号。
     *
     * @param keyword 触发词
     * @param weight  权重（同组内取最大值）
     * @param reason  归入的理由分组（也是返回给用户的可读说明）
     */
    private record Signal(String keyword, int weight, String reason) {
    }

    private static final List<Signal> SIGNALS = List.of(
            // 对比 / 差异：必须分别取到多份材料才能回答
            new Signal("对比", 3, "包含对比或差异类诉求"),
            new Signal("比较", 3, "包含对比或差异类诉求"),
            new Signal("区别", 3, "包含对比或差异类诉求"),
            new Signal("差异", 3, "包含对比或差异类诉求"),
            // 多对象拆分
            new Signal("分别", 2, "要求分别处理多个对象"),
            new Signal("各自", 2, "要求分别处理多个对象"),
            new Signal("以及", 2, "要求分别处理多个对象"),
            // 汇总 / 统计 / 枚举：需要跨多份材料聚合
            new Signal("汇总", 3, "要求汇总、统计或枚举"),
            new Signal("统计", 3, "要求汇总、统计或枚举"),
            new Signal("列出所有", 3, "要求汇总、统计或枚举"),
            new Signal("多少个", 3, "要求汇总、统计或枚举"),
            new Signal("多少篇", 3, "要求汇总、统计或枚举"),
            new Signal("一共", 2, "要求汇总、统计或枚举"),
            new Signal("总共", 2, "要求汇总、统计或枚举"),
            new Signal("数量", 2, "要求汇总、统计或枚举"),
            new Signal("所有", 2, "要求汇总、统计或枚举"),
            // 多跳推理 / 步骤
            new Signal("为什么", 2, "要求解释原因或给出步骤"),
            new Signal("原因", 2, "要求解释原因或给出步骤"),
            new Signal("如何", 2, "要求解释原因或给出步骤"),
            new Signal("怎么", 2, "要求解释原因或给出步骤"),
            new Signal("步骤", 2, "要求解释原因或给出步骤"),
            new Signal("流程", 2, "要求解释原因或给出步骤"),
            // 生成 / 整理
            new Signal("帮我写", 3, "要求生成或整理内容"),
            new Signal("方案", 2, "要求生成或整理内容"),
            new Signal("建议", 2, "要求生成或整理内容"),
            new Signal("整理", 2, "要求生成或整理内容"),
            new Signal("总结", 2, "要求生成或整理内容"));

    /** 拆分子查询的分隔符（保守集合：只切强分隔，避免把词组切坏） */
    private static final List<String> SUB_QUERY_SEPARATORS =
            List.of("；", ";", "。", "以及", "另外", "还有", "分别", " vs ", " VS ");

    private final RagProperties properties;

    @Override
    public QueryAnalysis analyze(String query) {
        String text = query == null ? "" : query.strip();
        if (text.isEmpty()) {
            return new QueryAnalysis(QueryIntent.SIMPLE_RETRIEVAL, 0.5, 0,
                    List.of("查询为空，按简单检索处理"), List.of(), analyzerName());
        }
        String lower = text.toLowerCase(Locale.ROOT);

        // ---- 1. 关键词信号：同组取最大权重，避免同义词重复计分 ----
        Map<String, Integer> reasonWeights = new LinkedHashMap<>();
        for (Signal signal : SIGNALS) {
            if (lower.contains(signal.keyword().toLowerCase(Locale.ROOT))) {
                reasonWeights.merge(signal.reason(), signal.weight(), Math::max);
            }
        }
        int score = reasonWeights.values().stream().mapToInt(Integer::intValue).sum();
        List<String> reasons = new ArrayList<>();
        reasonWeights.forEach((reason, weight) -> reasons.add(reason + "（权重 " + weight + "）"));

        // ---- 2. 结构信号 ----
        if (text.length() >= LONG_QUERY_LENGTH) {
            score++;
            reasons.add("查询较长（" + text.length() + " 字），可能包含多个诉求（权重 1）");
        }
        int clauses = countOccurrences(text, "；") + countOccurrences(text, ";");
        if (clauses > 0) {
            int weight = Math.min(clauses, 2);
            score += weight;
            reasons.add("包含 " + clauses + " 个分句分隔符（权重 " + weight + "）");
        }
        int questions = countOccurrences(text, "？") + countOccurrences(text, "?");
        if (questions >= MULTI_QUESTION_COUNT) {
            score++;
            reasons.add("包含多个问句（权重 1）");
        }

        // ---- 3. 分类与置信度 ----
        int threshold = Math.max(1, properties.getComplexThreshold());
        QueryIntent intent = score >= threshold ? QueryIntent.COMPLEX_TASK : QueryIntent.SIMPLE_RETRIEVAL;
        double confidence = intent == QueryIntent.COMPLEX_TASK
                ? Math.min(1.0, 0.5 + (double) score / (threshold * 2.0))
                : Math.min(1.0, 0.5 + (double) (threshold - score) / (threshold * 2.0));

        List<String> subQueries = intent == QueryIntent.COMPLEX_TASK ? decompose(text) : List.of();
        if (reasons.isEmpty()) {
            reasons.add("未命中任何复杂任务特征，按简单检索处理");
        }
        log.debug("查询分析完成 | intent={} | score={} | 置信度={} | 子查询数={}",
                intent, score, String.format("%.2f", confidence), subQueries.size());
        return new QueryAnalysis(intent, confidence, score, reasons, subQueries, analyzerName());
    }

    @Override
    public String analyzerName() {
        return "rule-based";
    }

    /**
     * 保守地拆分复合查询为多个子查询。
     *
     * <p>只在强分隔符处切分，并过滤过短片段：宁可拆不出来（退化为单次检索），
     * 也不要把一个完整语义切碎成无意义的碎片。更好的拆分留给阶段7 的 LLM 分析器。</p>
     *
     * @param text 查询文本
     * @return 子查询列表；无法有效拆分时返回空列表
     */
    private List<String> decompose(String text) {
        String working = text;
        for (String separator : SUB_QUERY_SEPARATORS) {
            working = working.replace(separator, "\u0001");
        }
        LinkedHashSet<String> parts = new LinkedHashSet<>();
        for (String piece : working.split("\u0001")) {
            String trimmed = piece.strip();
            if (trimmed.length() >= Math.max(1, properties.getMinSubQueryLength())) {
                parts.add(trimmed);
            }
        }
        // 只有拆出 2 个及以上子查询才有意义
        if (parts.size() < 2) {
            return List.of();
        }
        return parts.stream().limit(Math.max(1, properties.getMaxSubQueries())).toList();
    }

    /**
     * 统计子串出现次数。
     *
     * @param text   文本
     * @param target 子串
     * @return 出现次数
     */
    private int countOccurrences(String text, String target) {
        int count = 0;
        int index = text.indexOf(target);
        while (index >= 0) {
            count++;
            index = text.indexOf(target, index + target.length());
        }
        return count;
    }
}
