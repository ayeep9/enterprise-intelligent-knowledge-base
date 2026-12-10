package com.enterprise.kb.agent.plan;

import com.enterprise.kb.agent.core.AgentStep;
import com.enterprise.kb.agent.core.AgentTool.AgentContext;

import java.util.List;
import java.util.Map;

/**
 * Agent 规划器抽象 —— ReAct 循环里"思考 + 决策"的那一半。
 *
 * <p>把决策隔离在接口之后，是本阶段"双模式只改配置"能成立的前提：
 * 引擎只认 {@link Plan}，不关心决策来自确定性规则还是大模型。</p>
 *
 * <ul>
 *     <li>{@link LocalAgentPlanner}：本地模拟模式（默认）。规则决策，不联网、不需密钥、
 *         结果确定可复现，用于离线开发与自动化测试；</li>
 *     <li>{@link LlmAgentPlanner}：LLM 模式。接入具备 Function Calling 能力的对话模型，
 *         由模型自主决定下一步。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
public interface AgentPlanner {

    /**
     * 决定下一步动作。
     *
     * @param context 执行上下文
     * @param history 已有的思考与工具调用历史（按时间顺序，只读）
     * @return 下一步计划
     */
    Plan next(AgentContext context, List<AgentStep> history);

    /**
     * 规划器名称，写入响应与日志，便于确认当前跑在哪套模式下。
     *
     * @return 名称
     */
    String plannerName();

    /**
     * 一步计划：要么调用某个工具，要么宣告结束。
     *
     * @param thought     思考过程（为什么这么决策）
     * @param toolName    要调用的工具名；{@code finished=true} 时为空
     * @param arguments   工具参数
     * @param finished    是否已可终止
     * @param finalAnswer 终止时的最终回答
     * @author 企业智能知识库项目组
     */
    record Plan(String thought, String toolName, Map<String, Object> arguments,
                boolean finished, String finalAnswer) {

        /**
         * 构造"调用工具"的计划。
         *
         * @param thought   思考
         * @param toolName  工具名
         * @param arguments 参数
         * @return 计划
         */
        public static Plan call(String thought, String toolName, Map<String, Object> arguments) {
            return new Plan(thought, toolName, arguments == null ? Map.of() : arguments, false, null);
        }

        /**
         * 构造"终止"的计划。
         *
         * @param thought 思考
         * @param answer  最终回答
         * @return 计划
         */
        public static Plan finish(String thought, String answer) {
            return new Plan(thought, null, Map.of(), true, answer);
        }

        /**
         * 是否给出了具体工具。
         *
         * @return true 表示给出了非空工具名
         */
        public boolean hasTool() {
            return toolName != null && !toolName.isBlank();
        }
    }
}
