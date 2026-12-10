package com.enterprise.kb.agent;

import com.enterprise.kb.agent.config.AgentProperties;
import com.enterprise.kb.agent.core.AgentStep;
import com.enterprise.kb.agent.core.AgentTool;
import com.enterprise.kb.agent.core.AgentTool.AgentContext;
import com.enterprise.kb.agent.llm.ChatCompletionClient;
import com.enterprise.kb.agent.plan.AgentPlanner;
import com.enterprise.kb.agent.plan.LlmAgentPlanner;
import com.enterprise.kb.agent.tool.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * LLM 模式（Function Calling）离线测试。
 *
 * <p>用 JDK 自带的 {@link HttpServer} 起一个桩服务充当"对话模型"，
 * 因此<b>不需要任何真实密钥、也不出网</b>，却能把 llm 模式最容易出错的两块验证到位：</p>
 * <ol>
 *     <li><b>请求构造</b>：端点地址、鉴权头、工具定义（JSON Schema）、可见范围提示；</li>
 *     <li><b>响应解析与历史回放</b>：tool_calls 解析、tool_call_id 配对、
 *         模型不给结论时不崩、HTTP 失败不抛出。</li>
 * </ol>
 *
 * <p><b>为什么端点地址值得单独断言</b>：框架对 baseUrl 与请求路径是"替换"还是"拼接"
 * 并不统一，一旦按替换处理，请求会打到 {@code /chat/completions} 而 404——
 * 这种问题只会在真实调用时暴露，代价很高。所以这里显式断言完整路径。</p>
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class LlmAgentPlannerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final List<String> RECEIVED_PATHS = new CopyOnWriteArrayList<>();
    private static final List<String> RECEIVED_AUTH = new CopyOnWriteArrayList<>();
    private static final List<String> RECEIVED_BODIES = new CopyOnWriteArrayList<>();

    private static HttpServer server;
    private static String responseBody = "{}";
    private static int responseStatus = 200;

    @BeforeAll
    static void startStub() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            RECEIVED_PATHS.add(exchange.getRequestURI().getPath());
            RECEIVED_AUTH.add(exchange.getRequestHeaders().getFirst("Authorization"));
            RECEIVED_BODIES.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));

            byte[] bytes = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(responseStatus, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
    }

    @AfterAll
    static void stopStub() {
        if (server != null) {
            server.stop(0);
        }
    }

    @BeforeEach
    void reset() {
        RECEIVED_PATHS.clear();
        RECEIVED_AUTH.clear();
        RECEIVED_BODIES.clear();
        responseStatus = 200;
        responseBody = "{}";
    }

    // ==================================================================
    // 请求构造
    // ==================================================================

    @Test
    @DisplayName("应按 base-url 拼接出完整端点，并带上 Bearer 鉴权头")
    void shouldBuildEndpointAndAuthorizationHeader() {
        responseBody = toolCallResponse("document_statistics", "{\"kbId\":1}", "先统计");
        planner("http://127.0.0.1:" + server.getAddress().getPort() + "/v1").next(context(), List.of());

        assertThat(RECEIVED_PATHS.get(0)).as("不能被框架吃掉 /v1 基础路径").isEqualTo("/v1/chat/completions");
        assertThat(RECEIVED_AUTH.get(0)).isEqualTo("Bearer test-key");
    }

    @Test
    @DisplayName("base-url 已包含完整端点时应原样使用，不重复拼接")
    void shouldTolerateFullEndpointInBaseUrl() {
        responseBody = toolCallResponse("vector_search", "{\"query\":\"年假\"}", "");
        planner("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions")
                .next(context(), List.of());

        assertThat(RECEIVED_PATHS.get(0)).isEqualTo("/v1/chat/completions");
    }

    @Test
    @DisplayName("请求体应由注册表生成全部工具定义，含必填项、类型与数组元素类型")
    void shouldGenerateToolSchemaFromRegistry() throws Exception {
        responseBody = finalResponse("回答");
        planner(baseUrl()).next(context(), List.of());

        JsonNode body = MAPPER.readTree(RECEIVED_BODIES.get(0));
        assertThat(body.path("model").asText()).isEqualTo("deepseek-chat");
        assertThat(body.path("tool_choice").asText()).isEqualTo("auto");
        assertThat(body.path("temperature").asDouble()).isEqualTo(0.0);

        JsonNode tools = body.path("tools");
        assertThat(tools).as("工具定义必须与实际注册的工具一一对应").hasSize(3);
        List<String> names = new ArrayList<>();
        tools.forEach(node -> names.add(node.path("function").path("name").asText()));
        assertThat(names).containsExactly("document_statistics", "text_extraction", "vector_search");
        tools.forEach(node -> assertThat(node.path("type").asText()).isEqualTo("function"));

        JsonNode function = tools.get(0).path("function");
        assertThat(function.path("description").asText()).isNotBlank();
        JsonNode schema = function.path("parameters");
        assertThat(schema.path("type").asText()).isEqualTo("object");
        assertThat(schema.path("required")).anyMatch(node -> "query".equals(node.asText()));
        assertThat(schema.path("properties").path("kbIds").path("items").path("type").asText())
                .as("数组参数必须声明元素类型，否则严格校验的模型会拒绝")
                .isEqualTo("integer");
    }

    @Test
    @DisplayName("应把可见知识库范围写进提示，避免模型盲猜 kbId")
    void shouldTellModelTheVisibleScope() throws Exception {
        responseBody = finalResponse("回答");
        planner(baseUrl()).next(context(), List.of());

        JsonNode messages = MAPPER.readTree(RECEIVED_BODIES.get(0)).path("messages");
        assertThat(messages.get(0).path("role").asText()).isEqualTo("system");
        assertThat(messages.get(0).path("content").asText()).contains("禁止凭常识推测");
        assertThat(messages.get(1).path("role").asText()).isEqualTo("user");
        assertThat(messages.get(1).path("content").asText())
                .contains("当前可访问的知识库ID：[7, 8]")
                .contains("年假有几天");
    }

    // ==================================================================
    // 响应解析
    // ==================================================================

    @Test
    @DisplayName("模型返回 tool_calls 时应解析为工具调用计划")
    void shouldParseToolCall() {
        responseBody = toolCallResponse("document_statistics", "{\"kbId\":1}", "先统计规模");
        AgentPlanner.Plan plan = planner(baseUrl()).next(context(), List.of());

        assertThat(plan.finished()).isFalse();
        assertThat(plan.toolName()).isEqualTo("document_statistics");
        assertThat(plan.arguments()).containsEntry("kbId", 1);
        assertThat(plan.thought()).isEqualTo("先统计规模");
    }

    @Test
    @DisplayName("模型只给正文不给工具时应解析为终止计划")
    void shouldParseFinalAnswer() {
        responseBody = finalResponse("根据资料，年假为五天。");
        AgentPlanner.Plan plan = planner(baseUrl()).next(context(), List.of());

        assertThat(plan.finished()).isTrue();
        assertThat(plan.finalAnswer()).isEqualTo("根据资料，年假为五天。");
    }

    @Test
    @DisplayName("工具参数不是合法 JSON 时应降级为空参数，交由工具报出缺少必填项")
    void shouldTolerateBrokenArguments() {
        responseBody = toolCallResponse("vector_search", "这不是JSON", "");
        AgentPlanner.Plan plan = planner(baseUrl()).next(context(), List.of());

        assertThat(plan.finished()).isFalse();
        assertThat(plan.toolName()).isEqualTo("vector_search");
        assertThat(plan.arguments()).isEmpty();
    }

    @Test
    @DisplayName("模型既不调用工具也不给正文时应终止并给出可读说明，而不是抛异常")
    void shouldTerminateOnEmptyMessage() {
        responseBody = "{\"choices\":[{\"message\":{\"content\":\"\"}}]}";
        AgentPlanner.Plan plan = planner(baseUrl()).next(context(), List.of());

        assertThat(plan.finished()).isTrue();
        assertThat(plan.finalAnswer()).contains("模型未返回有效结果");
    }

    @Test
    @DisplayName("响应不是合法 JSON 时应终止并提示，而不是让异常冒泡")
    void shouldTerminateOnMalformedJson() {
        responseBody = "<html>502 Bad Gateway</html>";
        AgentPlanner.Plan plan = planner(baseUrl()).next(context(), List.of());

        assertThat(plan.finished()).isTrue();
        assertThat(plan.finalAnswer()).contains("无法解析");
    }

    @Test
    @DisplayName("模型返回 HTTP 错误时应终止并说明原因，且不静默降级")
    void shouldTerminateOnHttpError() {
        responseStatus = 500;
        responseBody = "{\"error\":\"internal\"}";
        AgentPlanner.Plan plan = planner(baseUrl()).next(context(), List.of());

        assertThat(plan.finished()).isTrue();
        assertThat(plan.finalAnswer()).contains("调用对话模型失败");
        assertThat(plan.thought()).as("终止原因里要带上真实错误信息").contains("调用对话模型失败");
    }

    // ==================================================================
    // 历史回放（Function Calling 协议要求 tool_call_id 一一对应）
    // ==================================================================

    @Test
    @DisplayName("历史回放应为每步生成 assistant.tool_calls 与配对的 tool 观测消息")
    void shouldReplayHistoryWithPairedToolCallIds() throws Exception {
        responseBody = finalResponse("最终回答");
        AgentStep step = new AgentStep(1, "先统计", "document_statistics",
                Map.of("kbId", 1), true, "知识库 1 共有 2 篇文档、2 个切片。", Map.of("documentCount", 2));

        AgentPlanner.Plan plan = planner(baseUrl()).next(context(), List.of(step));

        assertThat(plan.finished()).isTrue();
        JsonNode messages = MAPPER.readTree(RECEIVED_BODIES.get(0)).path("messages");
        assertThat(messages).as("system + user + assistant + tool").hasSize(4);

        JsonNode assistant = messages.get(2);
        assertThat(assistant.path("role").asText()).isEqualTo("assistant");
        assertThat(assistant.path("content").asText()).isEqualTo("先统计");
        JsonNode call = assistant.path("tool_calls").get(0);
        assertThat(call.path("id").asText()).isEqualTo("call_1");
        assertThat(call.path("type").asText()).isEqualTo("function");
        assertThat(call.path("function").path("name").asText()).isEqualTo("document_statistics");
        assertThat(call.path("function").path("arguments").asText()).contains("kbId");

        JsonNode toolMessage = messages.get(3);
        assertThat(toolMessage.path("role").asText()).isEqualTo("tool");
        assertThat(toolMessage.path("content").asText()).contains("2 篇文档");
        assertThat(toolMessage.path("tool_call_id").asText())
                .as("tool 消息必须与 assistant 的 tool_calls 配对，否则模型会拒绝后续请求")
                .isEqualTo(call.path("id").asText());
    }

    @Test
    @DisplayName("多轮历史应按轮次生成互不重复的 tool_call_id")
    void shouldGenerateDistinctCallIdsPerRound() throws Exception {
        responseBody = finalResponse("最终回答");
        List<AgentStep> history = List.of(
                new AgentStep(1, "检索", "vector_search", Map.of("query", "年假"), true, "命中 1 条", Map.of()),
                new AgentStep(2, "抽取", "text_extraction", Map.of("target", "金额"), true, "抽到 2 处", Map.of()));

        planner(baseUrl()).next(context(), history);

        JsonNode messages = MAPPER.readTree(RECEIVED_BODIES.get(0)).path("messages");
        assertThat(messages).hasSize(6);
        assertThat(messages.get(2).path("tool_calls").get(0).path("id").asText()).isEqualTo("call_1");
        assertThat(messages.get(4).path("tool_calls").get(0).path("id").asText()).isEqualTo("call_2");
        assertThat(messages.get(3).path("tool_call_id").asText()).isEqualTo("call_1");
        assertThat(messages.get(5).path("tool_call_id").asText()).isEqualTo("call_2");
    }

    // ==================================================================
    // 配置校验
    // ==================================================================

    @Test
    @DisplayName("llm 模式未配置密钥时应在构造期直接失败，而不是每个请求都返回错误")
    void shouldFailFastWithoutApiKey() {
        AgentProperties properties = new AgentProperties();
        properties.setMode("llm");
        properties.setApiKey("  ");

        assertThatThrownBy(() -> new ChatCompletionClient(properties, MAPPER))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("kb.agent.api-key");
    }

    @Test
    @DisplayName("base-url 为空时应在构造期失败")
    void shouldFailFastWithoutBaseUrl() {
        AgentProperties properties = new AgentProperties();
        properties.setMode("llm");
        properties.setApiKey("test-key");
        properties.setBaseUrl("");

        assertThatThrownBy(() -> new ChatCompletionClient(properties, MAPPER))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("base-url");
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    /**
     * 构造指向桩服务的规划器。
     *
     * @param baseUrl 基础地址
     * @return 规划器
     */
    private LlmAgentPlanner planner(String baseUrl) {
        AgentProperties properties = properties(baseUrl);
        return new LlmAgentPlanner(registry(), new ChatCompletionClient(properties, MAPPER));
    }

    /**
     * 构造 LLM 模式配置。
     *
     * @param baseUrl 基础地址
     * @return 配置
     */
    private AgentProperties properties(String baseUrl) {
        AgentProperties properties = new AgentProperties();
        properties.setMode("llm");
        properties.setApiKey("test-key");
        properties.setBaseUrl(baseUrl);
        properties.setModel("deepseek-chat");
        properties.setMaxRetries(0);
        properties.setTimeoutSeconds(5);
        return properties;
    }

    /**
     * 桩服务的地址。
     *
     * @return 基础地址
     */
    private String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    /**
     * 执行上下文。
     *
     * @return 上下文
     */
    private AgentContext context() {
        return new AgentContext("年假有几天", List.of(7L, 8L), 5);
    }

    /**
     * 构造含三个工具的注册表（用替身，本测试关注协议而非工具实现）。
     *
     * @return 注册表
     */
    private ToolRegistry registry() {
        return new ToolRegistry(List.of(
                new FakeTool("vector_search"),
                new FakeTool("document_statistics"),
                new FakeTool("text_extraction")));
    }

    /**
     * 构造 tool_calls 响应。
     *
     * @param name      工具名
     * @param arguments 参数 JSON 文本
     * @param content   模型正文
     * @return 响应 JSON
     */
    private String toolCallResponse(String name, String arguments, String content) {
        String escaped = arguments.replace("\\", "\\\\").replace("\"", "\\\"");
        return "{\"choices\":[{\"message\":{\"content\":\"" + content + "\",\"tool_calls\":[{\"id\":\"call_1\","
                + "\"type\":\"function\",\"function\":{\"name\":\"" + name + "\","
                + "\"arguments\":\"" + escaped + "\"}}]}}]}";
    }

    /**
     * 构造只有正文的响应。
     *
     * @param content 正文
     * @return 响应 JSON
     */
    private String finalResponse(String content) {
        return "{\"choices\":[{\"message\":{\"content\":\"" + content + "\"}}]}";
    }

    /**
     * 协议测试用的工具替身。
     */
    private static final class FakeTool implements AgentTool {

        private final String name;

        FakeTool(String name) {
            this.name = name;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String description() {
            return "测试工具 " + name;
        }

        @Override
        public List<ToolParameter> parameters() {
            return List.of(
                    new ToolParameter("query", "string", "查询文本", true),
                    new ToolParameter("kbIds", "array", "知识库ID", false),
                    new ToolParameter("topK", "integer", "返回条数", false));
        }

        @Override
        public ToolResult execute(Map<String, Object> arguments, AgentContext context) {
            return ToolResult.ok("替身结果", Map.of());
        }
    }
}
