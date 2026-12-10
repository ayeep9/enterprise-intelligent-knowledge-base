package com.enterprise.kb.agent.core;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.Map;

/**
 * 一次 ReAct 步骤：思考 → 选工具 → 调用 → 观测。
 *
 * <p>完整保留 {@code thought} 与 {@code observation}，是为了满足"维护对话思考与工具调用历史"
 * 的要求，也是可解释性的基础：出问题时能看出 agent 是"想错了"还是"工具给错了"。</p>
 *
 * @param round       轮次，从 1 开始
 * @param thought     本轮的思考（为什么选这个工具）
 * @param toolName    工具名；规划器给出非法工具时记录其原始值
 * @param arguments   调用参数
 * @param success     工具是否成功
 * @param observation 观测结果摘要
 * @param data        工具返回的结构化数据
 * @author 企业智能知识库项目组
 */
@Schema(description = "Agent 单步执行记录")
public record AgentStep(int round,
                        @Schema(description = "本轮思考") String thought,
                        @Schema(description = "调用的工具名") String toolName,
                        @Schema(description = "调用参数") Map<String, Object> arguments,
                        @Schema(description = "是否成功") boolean success,
                        @Schema(description = "观测结果摘要") String observation,
                        @Schema(description = "工具返回的结构化数据") Map<String, Object> data) {
}
