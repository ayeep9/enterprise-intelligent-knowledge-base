package com.enterprise.kb.agent.plan;

import com.enterprise.kb.agent.core.AgentStep;
import com.enterprise.kb.agent.core.AgentTool;
import com.enterprise.kb.agent.core.AgentTool.AgentContext;
import com.enterprise.kb.agent.llm.ChatCompletionClient;
import com.enterprise.kb.agent.tool.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * LLM 规划器（Function Calling 模式）。
 *
 * <p>打开方式：{@code kb.agent.mode=llm} + 配置 {@code kb.agent.api-key}。
 * 采用 OpenAI 兼容的 {@code /chat/completions} + {@code tools} 协议，默认指向 DeepSeek，
 * 换任何兼容该协议的服务只需改 {@code base-url} 与 {@code model}——
 * <b>业务代码一行都不用动</b>。</p>
 *
 * <p><b>为什么工具定义由注册表动态生成</b>：模型能调用哪些工具，必须与实际存在的工具
 * 严格一致。手写一份 JSON Schema 就会出现"改了工具忘了改 Schema"的漂移，
 * 表现为模型调用了一个不存在的函数或参数永远填错。</p>
 *
 * <p><b>历史回放需要 tool_call_id</b>：OpenAI 协议要求 assistant 的 tool_calls
 * 与后续 tool 消息通过 id 一一对应。这里按轮次生成确定性 id（{@code call_<轮次>}），
 * 因此不需要在 {@link AgentStep} 里额外存一个只在 LLM 模式下才有意义的字段。</p>
 *
 * <p><b>调用失败不降级到本地模拟</b>：网络或鉴权失败时直接把原因作为回答返回。
 * 静默降级会产出一个"看起来成功但质量完全不同"的结果，比明确报错更危险。</p>
 *
 * <p><b>阶段8 的调整</b>：HTTP 调用与错误语义下沉到
 * {@link ChatCompletionClient}，供 LLM 查询分析器（R-17）复用；
 * 本类的职责收敛为"拼消息、解析 message、产出计划"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "kb.agent.mode", havingValue = "llm")
public class LlmAgentPlanner implements AgentPlanner {

    /** 模式标识 */
    public static final String MODE = "llm";

    /** 系统提示：约束行为边界，尤其是"只依据工具结果回答" */
    private static final String SYSTEM_PROMPT = """
            你是企业知识库的检索助手。你可以调用工具来查找资料，然后基于工具返回的内容回答问题。

            规则：
            1. 只能依据工具返回的内容回答，禁止凭常识推测或编造；资料不足时明确说明"知识库中没有找到"。
            2. 需要具体事实、条款、数字时，先调用 vector_search 检索。
            3. 问"有多少篇/总量/类型分布"这类数量问题时，调用 document_statistics，不要用检索结果硬凑。
            4. 已经从检索结果中定位到某篇文档、又需要文档里的具体字段（金额、日期、条款号等）时，
               调用 text_extraction 精确抽取。
            5. 信息足够回答时就停止调用工具，直接给出结论，并说明结论来自哪篇文档。
            """;

    private final ToolRegistry toolRegistry;
    private final ChatCompletionClient chatClient;

    /**
     * 构造 LLM 规划器。
     *
     * @param toolRegistry 工具注册表
     * @param chatClient   对话模型客户端
     */
    public LlmAgentPlanner(ToolRegistry toolRegistry, ChatCompletionClient chatClient) {
        this.toolRegistry = toolRegistry;
        this.chatClient = chatClient;
    }

    @Override
    public String plannerName() {
        return "llm-" + chatClient.model();
    }

    @Override
    public Plan next(AgentContext context, List<AgentStep> history) {
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("tools", buildToolDefinitions());
        options.put("tool_choice", "auto");

        JsonNode message;
        try {
            message = chatClient.completeMessage(buildMessages(context, history), options);
        } catch (Exception ex) {
            log.error("调用对话模型失败 | model={} | 原因={}", chatClient.model(), ex.getMessage());
            return Plan.finish("调用对话模型失败：" + ex.getMessage() + "。",
                    "调用对话模型失败，无法完成本次请求：" + ex.getMessage());
        }
        return parse(message);
    }

    /**
     * 把查询与历史拼成 OpenAI 兼容的消息数组。
     *
     * @param context 上下文
     * @param history 历史
     * @return 消息数组
     */
    private List<Map<String, Object>> buildMessages(AgentContext context, List<AgentStep> history) {
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(ChatCompletionClient.message("system", SYSTEM_PROMPT));
        messages.add(ChatCompletionClient.message("user", buildUserPrompt(context)));

        for (AgentStep step : history) {
            String callId = "call_" + step.round();
            Map<String, Object> function = new LinkedHashMap<>();
            function.put("name", step.toolName() == null ? "" : step.toolName());
            function.put("arguments", chatClient.toJson(step.arguments() == null ? Map.of() : step.arguments()));

            Map<String, Object> call = new LinkedHashMap<>();
            call.put("id", callId);
            call.put("type", "function");
            call.put("function", function);

            Map<String, Object> assistant = ChatCompletionClient.message("assistant",
                    step.thought() == null ? "" : step.thought());
            assistant.put("tool_calls", List.of(call));
            messages.add(assistant);

            Map<String, Object> toolMessage = ChatCompletionClient.message("tool",
                    step.observation() == null ? "" : step.observation());
            toolMessage.put("tool_call_id", callId);
            messages.add(toolMessage);
        }
        return messages;
    }

    /**
     * 拼接用户提示：把可见范围显式告知模型。
     *
     * <p>不告诉模型有哪些知识库，它就会盲猜 kbId，然后收到一串"无权访问"的失败观测，
     * 白白浪费轮次。</p>
     *
     * @param context 上下文
     * @return 提示文本
     */
    private String buildUserPrompt(AgentContext context) {
        StringBuilder builder = new StringBuilder();
        builder.append("用户问题：").append(context.query()).append('\n');
        builder.append("当前可访问的知识库ID：").append(context.visibleKbIds()).append('\n');
        builder.append("如果问题限定了某个知识库，请在工具的 kbIds/kbId 参数中使用上面的ID。");
        return builder.toString();
    }

    /**
     * 由注册表生成工具定义（JSON Schema）。
     *
     * @return 工具定义数组
     */
    private List<Map<String, Object>> buildToolDefinitions() {
        List<Map<String, Object>> definitions = new ArrayList<>();
        for (AgentTool tool : toolRegistry.all()) {
            Map<String, Object> properties = new LinkedHashMap<>();
            List<String> required = new ArrayList<>();
            for (AgentTool.ToolParameter parameter : tool.parameters()) {
                Map<String, Object> property = new LinkedHashMap<>();
                property.put("type", parameter.type());
                property.put("description", parameter.description());
                if ("array".equals(parameter.type())) {
                    property.put("items", Map.of("type", "integer"));
                }
                properties.put(parameter.name(), property);
                if (parameter.required()) {
                    required.add(parameter.name());
                }
            }
            Map<String, Object> schema = new LinkedHashMap<>();
            schema.put("type", "object");
            schema.put("properties", properties);
            schema.put("required", required);

            Map<String, Object> function = new LinkedHashMap<>();
            function.put("name", tool.name());
            function.put("description", tool.description());
            function.put("parameters", schema);

            Map<String, Object> definition = new LinkedHashMap<>();
            definition.put("type", "function");
            definition.put("function", function);
            definitions.add(definition);
        }
        return definitions;
    }

    /**
     * 解析模型消息为计划。
     *
     * @param message {@code choices[0].message} 节点
     * @return 计划
     */
    private Plan parse(JsonNode message) {
        String content = message.path("content").asText("");
        JsonNode toolCalls = message.path("tool_calls");

        if (toolCalls.isArray() && !toolCalls.isEmpty()) {
            JsonNode call = toolCalls.get(0);
            String name = call.path("function").path("name").asText(null);
            String argumentsText = call.path("function").path("arguments").asText("{}");
            Map<String, Object> arguments = chatClient.parseArguments(argumentsText);
            String thought = content.isBlank() ? "决定调用工具 " + name : content;
            if (toolCalls.size() > 1) {
                // 引擎按一次一步执行：多工具并行会打乱"观测→再思考"的因果链
                log.info("模型一次返回了 {} 个工具调用，本轮只执行第一个 | 全部={}",
                        toolCalls.size(), toolCalls.findValuesAsText("name"));
            }
            return Plan.call(thought, name, arguments);
        }

        if (content.isBlank()) {
            return Plan.finish("模型既未调用工具也未给出内容。", "模型未返回有效结果，请稍后重试。");
        }
        return Plan.finish(content, content);
    }
}
