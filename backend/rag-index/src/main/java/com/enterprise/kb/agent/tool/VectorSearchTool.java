package com.enterprise.kb.agent.tool;

import com.enterprise.kb.agent.config.AgentProperties;
import com.enterprise.kb.agent.core.AgentTool;
import com.enterprise.kb.rag.dto.RagChunk;
import com.enterprise.kb.rag.service.HybridRetriever;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 工具①：知识库向量检索。
 *
 * <p>这是 Agent 最核心的工具，直接复用阶段6 的 {@link HybridRetriever}
 * （混合检索：向量召回 + 关键词重排），权限隔离由阶段5 的
 * {@code RetrievalService} 在向量库层面下推，本类<b>不重复实现检索</b>。</p>
 *
 * <p><b>工具入参只能收窄权限范围</b>：模型可能被诱导传入一个无权访问的知识库ID，
 * 因此这里先与引擎算出的可见集合求交集；交集为空直接返回失败观测，
 * 让模型有机会改用正确的知识库，而不是悄悄返回空结果让它误判为"库里没资料"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class VectorSearchTool implements AgentTool {

    /** 工具名 */
    public static final String TOOL_NAME = "vector_search";

    private final HybridRetriever hybridRetriever;
    private final AgentProperties agentProperties;

    @Override
    public String name() {
        return TOOL_NAME;
    }

    @Override
    public String description() {
        return "在企业知识库中做混合检索（向量召回 + 关键词重排），返回最相关的文档切片、"
                + "所属文档名与相关度得分。适合查找具体事实、条款、数字、结论。";
    }

    @Override
    public List<ToolParameter> parameters() {
        return List.of(
                new ToolParameter("query", "string", "检索用的自然语言查询文本", true),
                new ToolParameter("kbIds", "array", "限定的知识库ID数组，可选；不传则在全部可见知识库中检索", false),
                new ToolParameter("topK", "integer", "期望返回的切片条数，可选", false));
    }

    @Override
    public ToolResult execute(Map<String, Object> arguments, AgentContext context) {
        String query;
        try {
            query = AgentTool.requireStringArg(arguments, "query");
        } catch (IllegalArgumentException ex) {
            return ToolResult.fail("参数错误：" + ex.getMessage());
        }

        List<Long> requested = AgentTool.longListArg(arguments, "kbIds");
        List<Long> visible = context.visibleKbIds() == null ? List.of() : context.visibleKbIds();

        List<Long> scope;
        if (requested.isEmpty()) {
            scope = visible;
        } else {
            Set<Long> visibleSet = Set.copyOf(visible);
            scope = requested.stream().filter(visibleSet::contains).distinct().toList();
            if (scope.isEmpty()) {
                return ToolResult.fail("指定的知识库不在当前用户可见范围内，无权检索：" + requested);
            }
            if (scope.size() < requested.stream().distinct().count()) {
                log.warn("向量检索工具入参中含无权访问的知识库，已忽略 | requested={} | 实际范围={}",
                        requested, scope);
            }
        }

        int topK = AgentTool.intArg(arguments, "topK", context.topK());

        // 传入空集合时 RetrievalService 会回退到"全部可见知识库"，
        // 而可见集合本身为空时它返回空结果——两种情况都是安全的
        HybridRetriever.RetrievalOutcome outcome =
                hybridRetriever.retrieve(query, scope, topK, null);

        List<RagChunk> contexts = outcome.contexts();
        if (contexts.isEmpty()) {
            return ToolResult.ok(
                    "未检索到与「" + query + "」相关的切片（检索范围 " + outcome.searchedKbIds() + "）。",
                    Map.of("query", query,
                            "count", 0,
                            "searchedKbIds", outcome.searchedKbIds(),
                            "contexts", List.of()));
        }

        int limit = Math.max(1, agentProperties.getMaxFragmentsPerStep());
        int maxChars = Math.max(50, agentProperties.getMaxFragmentChars());
        List<Map<String, Object>> fragments = new ArrayList<>();
        for (RagChunk chunk : contexts.stream().limit(limit).toList()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("chunkId", chunk.getChunkId());
            item.put("docId", chunk.getDocId());
            item.put("docName", chunk.getDocName());
            item.put("kbId", chunk.getKbId());
            item.put("score", round4(chunk.getScore()));
            item.put("content", AgentTool.truncate(chunk.getContent(), maxChars));
            fragments.add(item);
        }

        RagChunk best = contexts.get(0);
        String summary = "检索到 " + contexts.size() + " 条相关切片，最相关的是《"
                + best.getDocName() + "》（相关度 " + round4(best.getScore()) + "）：\""
                + AgentTool.truncate(best.getContent(), maxChars) + "\"";

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("query", query);
        data.put("count", contexts.size());
        data.put("candidateCount", outcome.candidateCount());
        data.put("searchedKbIds", outcome.searchedKbIds());
        data.put("contexts", fragments);

        log.info("向量检索工具完成 | query={} | 范围={} | 命中={}", query, outcome.searchedKbIds(), contexts.size());
        return ToolResult.ok(summary, data);
    }

    /**
     * 保留四位小数，避免浮点尾数污染 JSON 与日志。
     *
     * @param value 原始值
     * @return 保留四位小数的值
     */
    private double round4(double value) {
        return Math.round(value * 10000d) / 10000d;
    }
}
