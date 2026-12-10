package com.enterprise.kb.agent.llm;

import com.enterprise.kb.agent.config.AgentProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 对话模型调用客户端（OpenAI 兼容协议）。
 *
 * <p><b>为什么把它从规划器里抽出来</b>：阶段8 新增的 LLM 查询分析器（R-17）需要发同一套
 * {@code /chat/completions} 请求。若各自实现一遍，端点拼接、鉴权头、超时与重试、
 * 错误语义就会出现两份，且一定会漂移——其中最危险的是"端点拼接"：
 * 一旦某一份把 {@code base-url} 的路径当成被替换而不是被拼接，请求就会 404，
 * 而且只在真实调用时才暴露。抽成单一组件后，这类问题只需要修一处、测一处。</p>
 *
 * <p><b>只做协议、不做业务</b>：本类不认识"工具"也不认识"意图"，
 * 只提供"给一组消息，拿回 {@code choices[0].message}"。
 * 工具定义、提示词、响应解释都留在各自的调用方。</p>
 *
 * <p><b>失败一律抛异常</b>：由调用方决定降级策略——ReAct 规划器选择"终止并说明原因"，
 * 查询分析器选择"退回规则实现"。客户端不替它们做决定。</p>
 *
 * <p><b>为什么必须按模式条件装配</b>：本类在构造期校验密钥（配置错误要在启动期暴露）。
 * 但"本地模拟模式"是默认模式且<b>不需要任何密钥</b>——若把这个 Bean 无条件注册，
 * 默认配置就会启动失败，"没有密钥也能跑"这条保证会当场失效。
 * 因此只在 LLM 规划器或 LLM 分析器真正启用时才创建它。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@ConditionalOnExpression("'${kb.agent.mode:local}'.equalsIgnoreCase('llm')"
        + " or '${kb.rag.analyzer:}'.equalsIgnoreCase('llm')")
public class ChatCompletionClient {

    private final AgentProperties properties;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;
    private final String chatCompletionsUrl;

    /**
     * 构造客户端。
     *
     * @param properties   Agent 配置（模型、地址、密钥、超时与重试）
     * @param objectMapper JSON 处理器
     * @throws IllegalStateException 缺少密钥或基础地址时抛出（启动期即失败）
     */
    public ChatCompletionClient(AgentProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;

        if (properties.getApiKey() == null || properties.getApiKey().isBlank()) {
            throw new IllegalStateException(
                    "kb.agent.mode=llm（或 kb.rag.analyzer=llm）时必须配置 kb.agent.api-key"
                            + "（建议用环境变量 KB_AGENT_API_KEY 注入）");
        }
        this.chatCompletionsUrl = resolveEndpoint(properties.getBaseUrl());

        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(10));
        factory.setReadTimeout(Duration.ofSeconds(Math.max(5, properties.getTimeoutSeconds())));
        this.restClient = RestClient.builder().requestFactory(factory).build();
        log.info("对话模型客户端已启用 | endpoint={} | model={}", chatCompletionsUrl, properties.getModel());
    }

    /**
     * 调用模型并返回 {@code choices[0].message}。
     *
     * @param messages 消息数组
     * @param options  额外请求字段（如 tools / tool_choice / response_format），可为空
     * @return message 节点
     * @throws IllegalStateException 网络失败、响应无法解析或缺少 message
     */
    public JsonNode completeMessage(List<Map<String, Object>> messages, Map<String, Object> options) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", properties.getModel());
        payload.put("messages", messages);
        payload.put("temperature", 0);
        if (options != null && !options.isEmpty()) {
            payload.putAll(options);
        }

        String body = call(payload);
        JsonNode root;
        try {
            root = objectMapper.readTree(body);
        } catch (Exception ex) {
            // 网关的 HTML 错误页、被截断的响应都会走到这里：措辞保持"无法解析"，便于调用方与用例断言
            throw new IllegalStateException("模型响应无法解析为 JSON：" + abbreviate(body), ex);
        }
        JsonNode message = root.path("choices").path(0).path("message");
        if (message.isMissingNode() || message.isNull()) {
            throw new IllegalStateException("模型响应中缺少 choices[0].message：" + abbreviate(body));
        }
        return message;
    }

    /**
     * 当前模型名。
     *
     * @return 模型名
     */
    public String model() {
        return properties.getModel();
    }

    /**
     * 当前端点地址（用于日志与响应中的可观测标识）。
     *
     * @return 端点
     */
    public String endpoint() {
        return chatCompletionsUrl;
    }

    /**
     * 把参数对象序列化为 JSON 文本。
     *
     * @param value 对象
     * @return JSON 文本；失败返回 {@code "{}"}
     */
    public String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            return "{}";
        }
    }

    /**
     * 解析 function call 的 arguments（协议中是 JSON 字符串）。
     *
     * @param text JSON 文本
     * @return 参数表；解析失败返回空表，由工具报出"缺少必填参数"
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> parseArguments(String text) {
        if (text == null || text.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(text, Map.class);
        } catch (Exception ex) {
            log.warn("工具参数不是合法 JSON | 原文={} | 原因={}", abbreviate(text), ex.getMessage());
            return Map.of();
        }
    }

    /**
     * 解析 JSON 文本为节点（供查询分析器复用）。
     *
     * @param text JSON 文本
     * @return 节点
     * @throws IllegalStateException 无法解析
     */
    public JsonNode parseJson(String text) {
        try {
            return objectMapper.readTree(text);
        } catch (Exception ex) {
            throw new IllegalStateException("无法解析模型返回的 JSON：" + abbreviate(text), ex);
        }
    }

    /**
     * 由配置的基础地址推导 chat/completions 端点。
     *
     * @param baseUrl 基础地址，例如 {@code https://api.deepseek.com/v1}
     * @return 完整端点地址
     */
    private static String resolveEndpoint(String baseUrl) {
        String base = baseUrl == null ? "" : baseUrl.strip();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        if (base.isEmpty()) {
            throw new IllegalStateException("kb.agent.base-url 不能为空");
        }
        // 容忍调用方直接配置完整端点
        return base.endsWith("/chat/completions") ? base : base + "/chat/completions";
    }

    /**
     * 发送请求，失败按配置重试。
     *
     * @param payload 请求体
     * @return 响应体
     */
    private String call(Map<String, Object> payload) {
        int attempts = Math.max(0, properties.getMaxRetries()) + 1;
        RuntimeException last = null;
        for (int i = 0; i < attempts; i++) {
            try {
                String body = restClient.post()
                        .uri(chatCompletionsUrl)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "Bearer " + properties.getApiKey())
                        .body(payload)
                        .retrieve()
                        .body(String.class);
                if (body == null || body.isBlank()) {
                    throw new IllegalStateException("模型返回空响应");
                }
                return body;
            } catch (RuntimeException ex) {
                last = ex;
                log.warn("对话模型调用失败（第 {}/{} 次）| endpoint={} | 原因={}",
                        i + 1, attempts, chatCompletionsUrl, ex.getMessage());
            }
        }
        throw last == null ? new IllegalStateException("未知错误") : last;
    }

    /**
     * 截断长文本用于日志与异常信息。
     *
     * @param text 文本
     * @return 截断后的文本
     */
    private String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        String stripped = text.strip();
        return stripped.length() <= 200 ? stripped : stripped.substring(0, 200) + "…";
    }

    /**
     * 构造一条消息（协议要求的 role/content 结构）。
     *
     * @param role    角色
     * @param content 内容
     * @return 消息
     */
    public static Map<String, Object> message(String role, String content) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("role", role);
        map.put("content", content == null ? "" : content);
        return map;
    }
}
