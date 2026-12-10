package com.enterprise.kb.agent.core;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

/**
 * 一次 Agent 运行的完整结果。
 *
 * <p>同时返回 {@code finalAnswer} 与 {@code steps}：前者是给人看的结论，
 * 后者是"这个结论是怎么来的"。只给结论的 Agent 是不可信的——
 * 用户无法判断它是查到了还是编的。</p>
 *
 * @param query             原始查询
 * @param mode              运行模式：local / llm
 * @param planner           规划器名称
 * @param visibleKbIds      本次运行可见的知识库范围（权限收窄后的结果）
 * @param rounds            实际执行轮数
 * @param terminated        是否正常终止（信息充足）
 * @param terminationReason 终止原因
 * @param finalAnswer       最终回答
 * @param steps             思考与工具调用历史
 * @param elapsedMs         耗时（毫秒）
 * @author 企业智能知识库项目组
 */
@Schema(description = "Agent 运行结果")
public record AgentRun(@Schema(description = "原始查询") String query,
                       @Schema(description = "运行模式：local / llm") String mode,
                       @Schema(description = "规划器名称") String planner,
                       @Schema(description = "本次可见的知识库范围") List<Long> visibleKbIds,
                       @Schema(description = "实际执行轮数") int rounds,
                       @Schema(description = "是否正常终止（信息充足）") boolean terminated,
                       @Schema(description = "终止原因") String terminationReason,
                       @Schema(description = "最终回答") String finalAnswer,
                       @Schema(description = "思考与工具调用历史") List<AgentStep> steps,
                       @Schema(description = "耗时（毫秒）") long elapsedMs) {
}
