package com.enterprise.kb.chat.dto;

import com.enterprise.kb.chat.model.ChatMessage;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 对话回答。
 *
 * <p>同时返回 {@code answer} 与 {@code steps}/{@code citations}：
 * 前者是结论，后者是"结论怎么来的"。Agent 类产品的可信度来自可核对，
 * 只给一句话答案的产品没法让人判断它是查到的还是编的。</p>
 *
 * @param sessionId         会话ID
 * @param messageId         本轮助手消息ID
 * @param historyId         【P4-03】本轮检索历史ID（已异步落库的历史记录主键；落库关闭或失败时为 null）
 * @param query             用户原始提问
 * @param effectiveQuery    实际发给 Agent 的查询（追问时会带上文，便于核对）
 * @param contextUsed       是否使用了会话上下文（追问判定命中）
 * @param contextMessages   本轮参与上下文窗口的消息条数
 * @param answer            回答内容
 * @param mode              Agent 模式（local / llm）
 * @param planner           规划器名称
 * @param rounds            Agent 执行轮数
 * @param terminated        是否正常收敛
 * @param terminationReason 终止原因
 * @param citations         引用来源
 * @param tools             本轮使用过的工具
 * @param steps             Agent 思考与工具调用轨迹
 * @param elapsedMs         端到端耗时（毫秒）
 * @param errorCode         失败错误码（成功为 null）
 * @param createdAt         生成时间
 * @author 企业智能知识库项目组
 */
@Schema(description = "对话回答")
public record ChatAnswer(@Schema(description = "会话ID") String sessionId,
                         @Schema(description = "助手消息ID") String messageId,
                         @Schema(description = "【P4-03】本轮检索历史ID（前端据此提交点赞/点踩；无则 null）")
                         Long historyId,
                         @Schema(description = "用户原始提问") String query,
                         @Schema(description = "实际发给 Agent 的查询") String effectiveQuery,
                         @Schema(description = "是否使用了会话上下文") boolean contextUsed,
                         @Schema(description = "参与上下文窗口的消息条数") int contextMessages,
                         @Schema(description = "回答内容") String answer,
                         @Schema(description = "Agent 模式") String mode,
                         @Schema(description = "规划器名称") String planner,
                         @Schema(description = "Agent 轮数") int rounds,
                         @Schema(description = "是否正常收敛") boolean terminated,
                         @Schema(description = "终止原因") String terminationReason,
                         @Schema(description = "引用来源") List<ChatMessage.Citation> citations,
                         @Schema(description = "本轮使用的工具") List<String> tools,
                         @Schema(description = "Agent 轨迹") List<ChatMessage.StepTrace> steps,
                         @Schema(description = "端到端耗时（毫秒）") long elapsedMs,
                         @Schema(description = "失败错误码") String errorCode,
                         @Schema(description = "生成时间") LocalDateTime createdAt) {
}
