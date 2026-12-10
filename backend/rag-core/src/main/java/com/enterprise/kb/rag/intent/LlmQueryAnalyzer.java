package com.enterprise.kb.rag.intent;

import com.enterprise.kb.agent.llm.ChatCompletionClient;
import com.enterprise.kb.rag.config.RagProperties;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * LLM 查询分析器（阶段8 处理 R-17）。
 *
 * <p><b>它解决的问题</b>：阶段6 的规则分析器靠词表判分，遇到"帮我把这几份文件里的责任条款
 * 挑出来比对一下"这类词表外表述就会判成简单检索——不是规则写错了，而是规则的天花板就在这里。</p>
 *
 * <p><b>为什么是"规则兜底 + LLM 处理歧义"而不是纯 LLM</b>：分析成本发生在<b>每一次</b>查询的最前面。
 * 因此这里不替换规则实现，而是在 LLM 可用时用它，出任何问题（无密钥、超时、返回不可解析、
 * 字段不合法）都<b>立即退回规则实现</b>并把降级原因写进 {@code reasons}。
 * 这样最坏情况的延迟与准确度就是阶段6 的水平，而不是"分析器挂了整个查询链路就挂了"。</p>
 *
 * <p><b>默认不启用</b>：需要显式设置 {@code kb.rag.analyzer=llm}。
 * 默认走规则既省成本又让测试完全离线——这也是本阶段"Redis/模型相关用例必须可自动化验证"
 * 的同一思路。</p>
 *
 * <p><b>为什么标 {@code @Primary}</b>：规则分析器是无条件注册的 Bean，
 * 注入方（{@code RagQueryService}）按 {@code QueryAnalyzer} 类型取。
 * 用 {@code @Primary} 可以让"切换分析器"只靠一个开关完成，
 * 既不需要改动阶段6 的注入代码，也不需要给既有 Bean 加条件注解。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Primary
@Component
@ConditionalOnProperty(name = "kb.rag.analyzer", havingValue = "llm")
public class LlmQueryAnalyzer implements QueryAnalyzer {

    /** 系统提示：要求严格输出 JSON，字段与规则分析器保持同一套语义 */
    private static final String SYSTEM_PROMPT = """
            你是企业知识库的查询分析器。判断用户问题属于哪一类，并只输出一个 JSON 对象。

            分类标准：
            - SIMPLE_RETRIEVAL：单点事实型问题，一次检索即可回答（"年假有几天"）。
            - COMPLEX_TASK：需要多次检索或跨材料聚合才能回答，例如对比、汇总、统计、
              分别处理多个对象、多跳推理、生成整理类诉求。

            输出格式（不要输出任何解释、不要用 Markdown 代码块）：
            {"intent":"SIMPLE_RETRIEVAL 或 COMPLEX_TASK",
             "confidence":0 到 1 之间的小数,
             "complexityScore":0 到 10 的整数,
             "reasons":["判定理由，中文，1-3 条"],
             "subQueries":["拆出的子查询，中文；无法拆分时给空数组，最多 3 条"]}

            要求：subQueries 只在确实包含多个独立诉求时才给；不要为了凑数把一个问题切碎。
            """;

    private final ChatCompletionClient chatClient;
    private final RuleBasedQueryAnalyzer ruleBasedAnalyzer;
    private final RagProperties ragProperties;

    /**
     * 构造 LLM 分析器。
     *
     * @param chatClient        对话模型客户端
     * @param ruleBasedAnalyzer 规则分析器（降级与兜底）
     * @param ragProperties     路由配置（子查询上限、复杂度阈值）
     */
    public LlmQueryAnalyzer(ChatCompletionClient chatClient,
                            RuleBasedQueryAnalyzer ruleBasedAnalyzer,
                            RagProperties ragProperties) {
        this.chatClient = chatClient;
        this.ruleBasedAnalyzer = ruleBasedAnalyzer;
        this.ragProperties = ragProperties;
    }

    @Override
    public QueryAnalysis analyze(String query) {
        String text = query == null ? "" : query.strip();
        if (text.isEmpty()) {
            return ruleBasedAnalyzer.analyze(query);
        }
        try {
            JsonNode message = chatClient.completeMessage(
                    List.of(ChatCompletionClient.message("system", SYSTEM_PROMPT),
                            ChatCompletionClient.message("user", text)),
                    null);
            return parse(text, message.path("content").asText(""));
        } catch (Exception ex) {
            log.warn("LLM 查询分析失败，降级为规则分析 | 问题={} | 原因={}", text, ex.getMessage());
            QueryAnalysis fallback = ruleBasedAnalyzer.analyze(text);
            List<String> reasons = new ArrayList<>(fallback.reasons());
            reasons.add("LLM 分析不可用，已降级为规则分析：" + ex.getMessage());
            return new QueryAnalysis(fallback.intent(), fallback.confidence(), fallback.complexityScore(),
                    List.copyOf(reasons), fallback.subQueries(), analyzerName() + "→rule-based");
        }
    }

    @Override
    public String analyzerName() {
        return "llm-" + chatClient.model();
    }

    /**
     * 解析模型返回的 JSON。
     *
     * <p>字段做了完整校验与收敛：模型给出非法 intent 时按复杂度分重新判定，
     * 子查询数量按配置裁剪，置信度裁剪到 [0,1]——<b>永远不把未经校验的模型输出直接喂给路由</b>。</p>
     *
     * @param query   原始问题
     * @param content 模型返回的正文
     * @return 分析结果
     */
    private QueryAnalysis parse(String query, String content) {
        String json = extractJson(content);
        if (json == null) {
            throw new IllegalStateException("模型未返回可解析的 JSON：" + abbreviate(content));
        }
        JsonNode node = chatClient.parseJson(json);

        int complexityScore = Math.max(0, Math.min(10, node.path("complexityScore").asInt(0)));
        QueryIntent intent = parseIntent(node.path("intent").asText(""));
        if (intent == null) {
            // 模型给了无法识别的分类：退回按复杂度分判定，而不是凭字符串乱猜
            int threshold = Math.max(1, ragProperties.getComplexThreshold());
            intent = complexityScore >= threshold ? QueryIntent.COMPLEX_TASK : QueryIntent.SIMPLE_RETRIEVAL;
        }
        double confidence = node.path("confidence").asDouble(0.5);
        if (Double.isNaN(confidence)) {
            confidence = 0.5;
        }
        confidence = Math.max(0.0, Math.min(1.0, confidence));

        List<String> reasons = readStringArray(node.path("reasons"));
        if (reasons.isEmpty()) {
            reasons = List.of("LLM 判定：" + intent + "（复杂度 " + complexityScore + "）");
        } else {
            reasons = new ArrayList<>(reasons);
            reasons.add("以上由 LLM 分析器判定（模型 " + chatClient.model() + "）");
        }

        List<String> subQueries = intent == QueryIntent.COMPLEX_TASK
                ? readStringArray(node.path("subQueries")).stream()
                        .filter(item -> item.length() >= Math.max(1, ragProperties.getMinSubQueryLength()))
                        .limit(Math.max(1, ragProperties.getMaxSubQueries()))
                        .toList()
                : List.of();

        log.debug("LLM 查询分析完成 | intent={} | 复杂度={} | 置信度={} | 子查询数={}",
                intent, complexityScore, String.format("%.2f", confidence), subQueries.size());
        return new QueryAnalysis(intent, confidence, complexityScore, List.copyOf(reasons),
                subQueries, analyzerName());
    }

    /**
     * 把模型输出里的 JSON 抠出来。
     *
     * <p>即便提示词明确要求"只输出 JSON"，模型仍可能裹上 Markdown 代码块或加一句解释，
     * 因此这里按"先剥代码块、再截取第一个花括号区块"的顺序容错。</p>
     *
     * @param content 模型正文
     * @return JSON 文本；找不到返回 null
     */
    private String extractJson(String content) {
        if (content == null || content.isBlank()) {
            return null;
        }
        String text = content.strip();
        if (text.startsWith("```")) {
            int firstLineEnd = text.indexOf('\n');
            int fenceEnd = text.lastIndexOf("```");
            if (firstLineEnd > 0 && fenceEnd > firstLineEnd) {
                text = text.substring(firstLineEnd + 1, fenceEnd).strip();
            }
        }
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        return start >= 0 && end > start ? text.substring(start, end + 1) : null;
    }

    /**
     * 解析意图字符串。
     *
     * @param value 模型返回值
     * @return 意图；无法识别返回 null
     */
    private QueryIntent parseIntent(String value) {
        if (value == null) {
            return null;
        }
        String normalized = value.strip().toUpperCase(java.util.Locale.ROOT);
        for (QueryIntent candidate : QueryIntent.values()) {
            if (candidate.name().equals(normalized)) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * 读取字符串数组字段（去空、去重、保序）。
     *
     * @param node 节点
     * @return 字符串列表
     */
    private List<String> readStringArray(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        LinkedHashSet<String> values = new LinkedHashSet<>();
        for (JsonNode item : node) {
            String text = item.asText("").strip();
            if (!text.isEmpty()) {
                values.add(text);
            }
        }
        return List.copyOf(values);
    }

    /**
     * 截断长文本用于异常信息。
     *
     * @param text 文本
     * @return 截断结果
     */
    private String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        String stripped = text.strip();
        return stripped.length() <= 200 ? stripped : stripped.substring(0, 200) + "…";
    }
}
