package com.enterprise.kb.chat.model;

import com.enterprise.kb.agent.core.AgentStep;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 会话消息（一轮对话的一条记录）。
 *
 * <p><b>助手消息里为什么带着工具轨迹</b>：本项目的 Agent 是"可解释"的——
 * 用户能看到答案是怎么来的（检索了哪些文档、抽了哪些片段）。
 * 只存一句答案，前端就无法展示"引用来源"，事后也无法复盘"这一轮为什么这么答"。</p>
 *
 * <p><b>轨迹只存摘要</b>：{@link StepTrace} 不保留工具返回的完整结构化数据
 * （那里面有整段正文），只留思考、参数、结论摘要。Redis 是按内存计价的，
 * 把正文副本写进去既贵又没必要——正文需要时回 MySQL 取。</p>
 *
 * @param id         消息ID
 * @param sessionId  所属会话
 * @param role       角色：USER / ASSISTANT
 * @param content    正文（用户问题或助手回答）
 * @param mode       作答时的 Agent 模式
 * @param citations  引用来源（助手消息）
 * @param tools      本轮使用过的工具名（助手消息）
 * @param steps      Agent 思考与工具调用轨迹（助手消息）
 * @param rounds     Agent 执行轮数（助手消息）
 * @param elapsedMs  耗时（毫秒）
 * @param errorCode  失败时的错误码（助手消息）
 * @param createdAt  创建时间
 * @author 企业智能知识库项目组
 */
@Schema(description = "会话消息")
public record ChatMessage(String id,
                          @Schema(description = "所属会话ID") String sessionId,
                          @Schema(description = "角色：USER / ASSISTANT") Role role,
                          @Schema(description = "正文") String content,
                          @Schema(description = "Agent 模式") String mode,
                          @Schema(description = "引用来源") List<Citation> citations,
                          @Schema(description = "本轮使用的工具") List<String> tools,
                          @Schema(description = "Agent 思考与工具调用轨迹") List<StepTrace> steps,
                          @Schema(description = "Agent 轮数") Integer rounds,
                          @Schema(description = "耗时（毫秒）") Long elapsedMs,
                          @Schema(description = "失败错误码") String errorCode,
                          @Schema(description = "创建时间") LocalDateTime createdAt) {

    /**
     * 消息角色。
     */
    public enum Role {

        /** 用户提问 */
        USER,

        /** 助手回答 */
        ASSISTANT
    }

    /**
     * 构造用户消息。
     *
     * @param id        消息ID
     * @param sessionId 会话ID
     * @param content   提问内容
     * @return 消息
     */
    public static ChatMessage user(String id, String sessionId, String content) {
        return new ChatMessage(id, sessionId, Role.USER, content, null, List.of(), List.of(),
                List.of(), null, null, null, LocalDateTime.now());
    }

    /**
     * 构造助手消息。
     *
     * @param id        消息ID
     * @param sessionId 会话ID
     * @param content   回答内容
     * @param mode      Agent 模式
     * @param citations 引用来源
     * @param tools     使用过的工具
     * @param steps     轨迹
     * @param rounds    轮数
     * @param elapsedMs 耗时
     * @param errorCode 错误码（成功为 null）
     * @return 消息
     */
    public static ChatMessage assistant(String id, String sessionId, String content, String mode,
                                        List<Citation> citations, List<String> tools,
                                        List<StepTrace> steps, Integer rounds, Long elapsedMs,
                                        String errorCode) {
        return new ChatMessage(id, sessionId, Role.ASSISTANT, content, mode,
                citations == null ? List.of() : citations,
                tools == null ? List.of() : tools,
                steps == null ? List.of() : steps,
                rounds, elapsedMs, errorCode, LocalDateTime.now());
    }

    /**
     * 引用来源。
     *
     * @param docName 文档名
     * @param docId   文档ID
     * @param kbId    知识库ID
     * @param chunkId 切片ID
     * @param score   相关度
     * @author 企业智能知识库项目组
     */
    @Schema(description = "引用来源")
    public record Citation(String docName, Long docId, Long kbId, Long chunkId, Double score) {
    }

    /**
     * Agent 单步轨迹（精简版）。
     *
     * @param round       轮次
     * @param thought     思考
     * @param toolName    工具名
     * @param arguments   参数
     * @param success     是否成功
     * @param observation 观测摘要（截断）
     * @author 企业智能知识库项目组
     */
    @Schema(description = "Agent 单步轨迹")
    public record StepTrace(int round, String thought, String toolName, Map<String, Object> arguments,
                            boolean success, String observation) {

        /**
         * 由阶段7 的 Agent 步骤构建精简轨迹。
         *
         * @param step     步骤
         * @param maxChars 观测摘要最大字符数
         * @return 轨迹
         */
        public static StepTrace of(AgentStep step, int maxChars) {
            String observation = step.observation() == null ? "" : step.observation().strip();
            if (observation.length() > maxChars) {
                observation = observation.substring(0, Math.max(1, maxChars)) + "…";
            }
            Map<String, Object> arguments = step.arguments() == null
                    ? Map.of() : new LinkedHashMap<>(step.arguments());
            return new StepTrace(step.round(), step.thought(), step.toolName(), arguments,
                    step.success(), observation);
        }
    }
}
