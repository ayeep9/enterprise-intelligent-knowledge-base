package com.enterprise.kb.agent.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Agent 配置，对应 {@code kb.agent.*}。
 *
 * <p><b>双模式是本阶段的核心约束</b>：</p>
 * <ul>
 *     <li>{@code local}（默认）：<b>本地模拟模式</b>。用确定性规则规划下一步动作，
 *         不需要任何 API Key、不联网，可完全离线跑通 ReAct 循环
 *         （思考 → 选工具 → 调用 → 接收结果 → 继续/终止）；</li>
 *     <li>{@code llm}：<b>LLM 模式</b>。接入具备 Function Calling 能力的对话模型
 *         （默认 DeepSeek，OpenAI 兼容协议），由模型自主决定调用哪个工具。</li>
 * </ul>
 *
 * <p>两种模式共用同一套 ReAct 引擎、同一套工具与同一套权限逻辑，
 * 切换只改 {@code kb.agent.mode} 一行，业务代码零改动。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.agent")
public class AgentProperties {

    /** 运行模式：local（本地模拟，默认）/ llm（真实模型 Function Calling） */
    private String mode = "local";

    /**
     * ReAct 循环的最大轮数。
     *
     * <p>这是<b>硬性保护</b>：无论规划器多聪明，都必须有一个不可越过的轮数上限。
     * 模型陷入"反复调用同一工具"是 ReAct 最典型的失败模式，
     * 只靠提示词约束不住，必须在引擎里兜底。</p>
     */
    private int maxRounds = 6;

    /** 每次工具调用默认返回的片段条数 */
    private int topK = 5;

    /** 单次工具返回给规划器/答案的最大片段数，避免上下文膨胀 */
    private int maxFragmentsPerStep = 3;

    /** 单个片段在观测结果中的最大字符数，超出则截断 */
    private int maxFragmentChars = 200;

    // ---------------- LLM 模式 ----------------

    /** OpenAI 兼容协议的 API 基础地址 */
    private String baseUrl = "https://api.deepseek.com/v1";

    /** 模型名称 */
    private String model = "deepseek-chat";

    /** API Key；建议通过环境变量 KB_AGENT_API_KEY 注入，不要写进仓库 */
    private String apiKey;

    /** 单次请求超时（秒） */
    private int timeoutSeconds = 60;

    /** 可重试失败的最大重试次数 */
    private int maxRetries = 1;

    /** 是否启用 LLM 模式（由 mode 推导，便于日志与校验） */
    public boolean isLlmMode() {
        return "llm".equalsIgnoreCase(mode);
    }
}
