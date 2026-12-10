package com.enterprise.kb.chat.service;

import com.enterprise.kb.agent.config.AgentProperties;
import com.enterprise.kb.agent.core.AgentRun;
import com.enterprise.kb.agent.core.AgentStep;
import com.enterprise.kb.agent.service.AgentService;
import com.enterprise.kb.chat.dto.ChatAnswer;
import com.enterprise.kb.chat.model.ChatMessage;
import com.enterprise.kb.chat.model.ChatSession;
import com.enterprise.kb.chat.store.ChatSessionStore;
import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.rag.dto.RagChunk;
import com.enterprise.kb.rag.entity.KbRagQueryHistory;
import com.enterprise.kb.rag.retrieval.FusionStrategy;
import com.enterprise.kb.rag.retrieval.RetrievalProperties;
import com.enterprise.kb.rag.retrieval.RetrievalStrategy;
import com.enterprise.kb.rag.service.RagQueryHistoryService;
import com.enterprise.kb.log.QueryLogStore;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 对话服务：会话编排 + 多轮上下文 + 接入 Agent（阶段8 同时处理 R-25）。
 *
 * <p><b>R-25 为什么在这里落地</b>：阶段7 交付的 {@code AgentService} 已经能自主多轮调用工具，
 * 它缺的不是能力而是"入口"——一个能承载上下文、能返回答案给用户的地方。
 * 阶段6 的 {@code /api/rag/query} 装不下答案（响应结构里只有上下文切片），
 * 而对话接口天然要返回答案，因此把 Agent 接在<b>对话链路</b>上是成本最低、也最自然的落点，
 * 且完全不需要改动阶段6/7 的任何代码。</p>
 *
 * <p><b>多轮上下文怎么用</b>：会话历史存在 Redis，每次提问先取"上下文窗口"
 * （条数 + 字符双重截断，防止膨胀）。当本轮问题被判定为<b>追问</b>时
 * （短问题且含指代词/连接词，如"那事假呢"），把上一轮问题拼在<b>前面</b>再交给 Agent，
 * 让"它/那"这类指代有所指。</p>
 *
 * <p><b>这套上下文机制的边界（必须说清）</b>：它是"拼接上文"的近似实现，不是真正的指代消解——
 * 模型选工具时看到的仍是一段文本，若追问里换了一个抽取目标，
 * 需要靠"最后出现的目标词优先"这类规则兜住（见 {@code LocalAgentPlanner} 的说明）。
 * 真正的做法是把结构化历史传给规划器，那需要给阶段7 的规划器接口加参数，登记为 R-26。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatService {

    /** 追问标志词：出现且问题较短时才认为依赖上文 */
    private static final List<String> FOLLOW_UP_MARKERS = List.of(
            "它", "他", "她", "这个", "那个", "这些", "那些", "那", "这",
            "还有", "另外", "继续", "接着", "再", "呢");

    private final ChatSessionStore sessionStore;
    private final AgentService agentService;
    private final AgentProperties agentProperties;
    private final QueryLogStore queryLogStore;

    /**
     * 【P4-03】检索历史写入（问答链路的缺口就在这里：{@code /api/chat/ask} 走 Agent 编排，
     * 从不经过 {@code RagQueryService}，所以此前问完一轮历史里什么都没有）。
     *
     * <p>字段注入保持"缺省不影响问答"：精简环境或单测没这个 Bean 时，问答照常返回，只是不写历史。</p>
     */
    @Autowired(required = false)
    private RagQueryHistoryService historyService;

    /**
     * 【P4-03】检索策略口径（只读）：把当前生效的检索策略/融合/阈值写进历史，
     * 便于排查"同样的问题为什么两次召回不同"。
     */
    @Autowired(required = false)
    private RetrievalProperties retrievalProperties;

    /** 追问判定的长度上限 */
    @Value("${kb.chat.follow-up-max-length:8}")
    private int followUpMaxLength;

    /** 轨迹摘要的字符上限 */
    @Value("${kb.chat.step-observation-chars:200}")
    private int stepObservationChars;

    // ==================================================================
    // 会话管理
    // ==================================================================

    /**
     * 创建会话。
     *
     * @param title 标题（可为空）
     * @return 会话
     */
    public ChatSession createSession(String title) {
        return sessionStore.create(SecurityUtils.getCurrentUserId(), title, currentMode());
    }

    /**
     * 列出当前用户的会话。
     *
     * @return 会话列表（按更新时间倒序）
     */
    public List<ChatSession> listSessions() {
        return sessionStore.listOf(SecurityUtils.getCurrentUserId());
    }

    /**
     * 查询会话详情。
     *
     * @param sessionId 会话ID
     * @return 会话
     */
    public ChatSession getSession(String sessionId) {
        return sessionStore.require(sessionId, SecurityUtils.getCurrentUserId());
    }

    /**
     * 读取会话消息。
     *
     * @param sessionId 会话ID
     * @param limit     条数
     * @return 消息列表（时间正序）
     */
    public List<ChatMessage> listMessages(String sessionId, int limit) {
        Long userId = SecurityUtils.getCurrentUserId();
        sessionStore.require(sessionId, userId);
        return sessionStore.messages(sessionId, limit);
    }

    /**
     * 重命名会话。
     *
     * @param sessionId 会话ID
     * @param title     新标题
     * @return 会话
     */
    public ChatSession renameSession(String sessionId, String title) {
        return sessionStore.rename(sessionId, SecurityUtils.getCurrentUserId(), title);
    }

    /**
     * 删除会话。
     *
     * @param sessionId 会话ID
     */
    public void deleteSession(String sessionId) {
        sessionStore.delete(sessionId, SecurityUtils.getCurrentUserId());
    }

    /**
     * 清空会话消息（保留会话）。
     *
     * @param sessionId 会话ID
     * @return 清空后的会话
     */
    public ChatSession clearMessages(String sessionId) {
        return sessionStore.clearMessages(sessionId, SecurityUtils.getCurrentUserId());
    }

    // ==================================================================
    // 问答
    // ==================================================================

    /**
     * 提问：加载上下文 → 追问补全 → 调用 Agent → 落库消息 → 记查询日志。
     *
     * @param request 提问请求
     * @return 回答
     */
    public ChatAnswer ask(com.enterprise.kb.chat.dto.ChatRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        String username = SecurityUtils.getLoginUser().getUsername();
        long startAt = System.currentTimeMillis();

        ChatSession session = resolveSession(request.getSessionId(), request.getQuery(), userId);

        // 1. 上下文窗口（条数 + 字符双重截断）
        List<ChatMessage> context = sessionStore.contextWindow(session.id());
        String previousQuestion = lastUserQuestion(context);
        String effectiveQuery = composeEffectiveQuery(request.getQuery(), previousQuestion);
        boolean contextUsed = !effectiveQuery.equals(request.getQuery());

        // 2. 先落用户消息：即使 Agent 失败，用户也能在会话里看到自己问过什么
        sessionStore.appendMessage(session.id(), ChatMessage.user(newId(), session.id(), request.getQuery()));

        // 3. 交给 Agent（阶段7 的引擎，本阶段只做编排）
        AgentRun run;
        try {
            run = agentService.run(effectiveQuery, request.getKbIds(), request.getTopK());
        } catch (RuntimeException ex) {
            log.error("对话调用 Agent 失败 | sessionId={} | userId={} | 原因={}",
                    session.id(), userId, ex.getMessage(), ex);
            sessionStore.appendMessage(session.id(), ChatMessage.assistant(newId(), session.id(),
                    "本轮回答失败：" + ex.getMessage(), currentMode(), List.of(), List.of(), List.of(),
                    0, System.currentTimeMillis() - startAt, "SYSTEM_ERROR"));
            sessionStore.updateSession(session.touched(request.getQuery(), currentMode()));
            queryLogStore.record(logEntry(userId, username, session.id(), request.getQuery(),
                    effectiveQuery, null, "failed", 0, 0, System.currentTimeMillis() - startAt,
                    false, "SYSTEM_ERROR"));
            throw ex;
        }

        // 4. 组装并落助手消息
        List<ChatMessage.Citation> citations = citationsOf(run.steps());
        List<String> tools = toolsOf(run.steps());
        List<ChatMessage.StepTrace> steps = run.steps().stream()
                .map(step -> ChatMessage.StepTrace.of(step, stepObservationChars))
                .toList();
        long elapsed = System.currentTimeMillis() - startAt;
        String messageId = newId();
        ChatMessage assistantMessage = ChatMessage.assistant(messageId, session.id(), run.finalAnswer(),
                run.mode(), citations, tools, steps, run.rounds(), elapsed, null);
        sessionStore.appendMessage(session.id(), assistantMessage);
        sessionStore.updateSession(session.touched(request.getQuery(), run.mode()));

        // 5. 查询日志（R-20）：会话层一条，便于离线统计"对话量/缓存/耗时"
        queryLogStore.record(logEntry(userId, username, session.id(), request.getQuery(), effectiveQuery,
                tools.isEmpty() ? null : String.join(">", tools), run.mode(), citations.size(),
                run.rounds(), elapsed, run.terminated(), null));

        log.info("对话完成 | sessionId={} | userId={} | 轮数={} | 引用={} | 上下文使用={} | 耗时={}ms",
                session.id(), userId, run.rounds(), citations.size(), contextUsed, elapsed);

        // 【P4-03】检索历史：先在本线程把实体组装好并预分配主键（historyId 要回给前端做反馈绑定），
        // 再异步落库——提交失败/落库失败都不会影响本次回答。
        Long historyId = recordRetrievalHistory(userId, session.id(), request, citations, elapsed);

        return new ChatAnswer(session.id(), messageId, historyId, request.getQuery(), effectiveQuery, contextUsed,
                context.size(), run.finalAnswer(), run.mode(), run.planner(), run.rounds(),
                run.terminated(), run.terminationReason(), citations, tools, steps, elapsed, null,
                LocalDateTime.now());
    }

    /**
     * 查询日志：当前用户自己的最近记录。
     *
     * @param limit 条数
     * @return 日志条目
     */
    public List<QueryLogStore.QueryLogEntry> myQueryLogs(int limit) {
        return queryLogStore.recentOf(SecurityUtils.getCurrentUserId(), limit);
    }

    // ==================================================================
    // 内部
    // ==================================================================

    /**
     * 解析目标会话：未指定则新建。
     *
     * @param sessionId 会话ID
     * @param query     首问内容
     * @param userId    用户ID
     * @return 会话
     */
    private ChatSession resolveSession(String sessionId, String query, Long userId) {
        if (sessionId == null || sessionId.isBlank()) {
            ChatSession created = sessionStore.create(userId, query, currentMode());
            log.info("对话未指定会话，已自动新建 | sessionId={} | userId={}", created.id(), userId);
            return created;
        }
        return sessionStore.require(sessionId, userId);
    }

    /**
     * 构造实际交给 Agent 的查询：判定为追问时拼上上一轮问题。
     *
     * @param query            本轮提问
     * @param previousQuestion 上一轮用户提问（可为 null）
     * @return 实际查询
     */
    private String composeEffectiveQuery(String query, String previousQuestion) {
        if (previousQuestion == null || previousQuestion.isBlank() || !isFollowUp(query)) {
            return query;
        }
        // 上文在前、本轮在后：规划器取"最后出现的目标词"，因此本轮诉求优先生效
        return "上文：" + previousQuestion + "；当前问题：" + query;
    }

    /**
     * 判断是否属于追问（依赖上文）。
     *
     * <p>条件刻意保守：<b>既短又含指代/连接词</b>才算追问。
     * 只看长度会把"年假几天"这种独立问题也拼上无关上文，反而污染检索。</p>
     *
     * @param query 提问
     * @return true 表示追问
     */
    private boolean isFollowUp(String query) {
        if (query == null) {
            return false;
        }
        String stripped = query.strip();
        if (stripped.isEmpty() || stripped.length() > Math.max(2, followUpMaxLength)) {
            return false;
        }
        return FOLLOW_UP_MARKERS.stream().anyMatch(stripped::contains);
    }

    /**
     * 取上下文里最后一条用户提问。
     *
     * @param context 上下文消息
     * @return 提问；无则返回 null
     */
    private String lastUserQuestion(List<ChatMessage> context) {
        for (int i = context.size() - 1; i >= 0; i--) {
            ChatMessage message = context.get(i);
            if (message.role() == ChatMessage.Role.USER && message.content() != null) {
                return message.content();
            }
        }
        return null;
    }

    /**
     * 从 Agent 步骤里提取引用来源（检索片段 + 抽取片段都算引用）。
     *
     * @param steps 步骤
     * @return 引用列表（按切片去重，保留首次出现的分数）
     */
    private List<ChatMessage.Citation> citationsOf(List<AgentStep> steps) {
        Map<Long, ChatMessage.Citation> byChunk = new LinkedHashMap<>();
        for (AgentStep step : steps) {
            if (!step.success() || step.data() == null) {
                continue;
            }
            collectCitations(step.data().get("contexts"), step.data(), byChunk);
            collectCitations(step.data().get("fragments"), step.data(), byChunk);
        }
        return List.copyOf(byChunk.values());
    }

    /**
     * 从工具数据里收集引用项。
     *
     * @param raw       片段列表（contexts 或 fragments）
     * @param stepData  步骤数据（提供文档名兜底）
     * @param collector 收集器
     */
    private void collectCitations(Object raw, Map<String, Object> stepData,
                                  Map<Long, ChatMessage.Citation> collector) {
        if (!(raw instanceof List<?> list)) {
            return;
        }
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map)) {
                continue;
            }
            Long chunkId = asLong(map.get("chunkId"));
            if (chunkId == null || collector.containsKey(chunkId)) {
                continue;
            }
            String docName = asString(map.get("docName"));
            if (docName == null) {
                docName = asString(stepData.get("docName"));
            }
            collector.put(chunkId, new ChatMessage.Citation(docName,
                    asLong(map.get("docId")) != null ? asLong(map.get("docId")) : asLong(stepData.get("documentId")),
                    asLong(map.get("kbId")) != null ? asLong(map.get("kbId")) : asLong(stepData.get("kbId")),
                    chunkId, asDouble(map.get("score"))));
        }
    }

    /**
     * 从步骤里提取使用过的工具名（去重、保持调用顺序）。
     *
     * @param steps 步骤
     * @return 工具名列表
     */
    private List<String> toolsOf(List<AgentStep> steps) {
        List<String> tools = new ArrayList<>();
        for (AgentStep step : steps) {
            if (step.toolName() != null && !tools.contains(step.toolName())) {
                tools.add(step.toolName());
            }
        }
        return tools;
    }

    /**
     * 构造查询日志条目。
     *
     * @param userId         用户ID
     * @param username       登录名
     * @param sessionId      会话ID
     * @param query          原始提问
     * @param effectiveQuery 实际查询
     * @param strategy       工具链 / 策略
     * @param mode           模式
     * @param hitCount       引用条数
     * @param rounds         轮数
     * @param elapsedMs      耗时
     * @param success        是否成功
     * @param errorCode      错误码
     * @return 日志条目
     */
    private QueryLogStore.QueryLogEntry logEntry(Long userId, String username, String sessionId, String query,
                                                 String effectiveQuery, String strategy, String mode,
                                                 int hitCount, int rounds, long elapsedMs,
                                                 boolean success, String errorCode) {
        return QueryLogStore.QueryLogEntry.builder()
                .timestamp(System.currentTimeMillis())
                .userId(userId)
                .username(username)
                .source(QueryLogStore.SOURCE_CHAT)
                .query(query)
                .sessionId(sessionId)
                .strategy(strategy)
                .hitCount(hitCount)
                .rounds(rounds)
                .elapsedMs(elapsedMs)
                .success(success)
                .errorCode(errorCode)
                .build();
    }

    /**
     * 当前 Agent 模式（直接读阶段7 的配置，与会话里记录的值保持一致）。
     *
     * @return 模式名
     */
    private String currentMode() {
        return agentProperties.getMode();
    }

    /**
     * 生成消息ID。
     *
     * @return UUID
     */
    private String newId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    /**
     * 安全转 String。
     *
     * @param value 原值
     * @return 字符串或 null
     */
    private String asString(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    /**
     * 安全转 Long。
     *
     * @param value 原值
     * @return Long 或 null
     */
    private Long asLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return value == null ? null : Long.valueOf(String.valueOf(value));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /**
     * 安全转 Double。
     *
     * @param value 原值
     * @return Double 或 null
     */
    private Double asDouble(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        try {
            return value == null ? null : Double.valueOf(String.valueOf(value));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /**
     * 【P4-03】写一条问答链路的检索历史（旁路，永不抛出）。
     *
     * @param userId    当前用户
     * @param sessionId 会话ID
     * @param request   提问请求
     * @param citations 本轮引用（含 chunkId/docId/kbId/score，不含正文）
     * @param elapsedMs 端到端耗时
     * @return 预分配的历史ID；未启用或异常时返回 null
     */
    private Long recordRetrievalHistory(Long userId, String sessionId,
                                        com.enterprise.kb.chat.dto.ChatRequest request,
                                        List<ChatMessage.Citation> citations, long elapsedMs) {
        if (historyService == null) {
            return null;
        }
        try {
            List<RagChunk> chunks = toChunks(citations);
            String strategy = retrievalStrategyName();
            String fusion = retrievalFusionName();
            Double threshold = retrievalThreshold();
            KbRagQueryHistory history = historyService.build(userId, sessionId, request.getKbIds(),
                    request.getQuery(), request.getTopK(), null,
                    // 【P4-03】只能按"知识库个数"判断单库/多库：引用条数多不等于并行检索
                    request.getKbIds() != null && request.getKbIds().size() > 1
                            ? RagQueryHistoryService.MODE_PARALLEL : RagQueryHistoryService.MODE_SINGLE,
                    "success", elapsedMs, chunks, chunks.size(), 0,
                    strategy, fusion, threshold, sourcesJson(chunks));
            // 预分配主键：异步落库前就要把 id 回给前端，否则前端提交反馈时无 id 可绑
            history.setId(IdWorker.getId());
            historyService.recordAsync(history);
            return history.getId();
        } catch (Exception ex) {
            log.warn("【P4-03】问答检索历史写入失败（不影响回答） | sessionId={} | userId={} | 原因={}",
                    sessionId, userId, ex.getMessage());
            return null;
        }
    }

    /**
     * 引用转检索分片（只保留可归档字段，<b>不含正文</b>）。
     *
     * @param citations 引用列表
     * @return 分片列表
     */
    private List<RagChunk> toChunks(List<ChatMessage.Citation> citations) {
        if (citations == null || citations.isEmpty()) {
            return List.of();
        }
        List<RagChunk> chunks = new ArrayList<>(citations.size());
        for (ChatMessage.Citation citation : citations) {
            if (citation == null) {
                continue;
            }
            chunks.add(RagChunk.builder()
                    .chunkId(citation.chunkId())
                    .docId(citation.docId())
                    .docName(citation.docName())
                    .kbId(citation.kbId())
                    .score(citation.score() == null ? 0D : citation.score())
                    .build());
        }
        return chunks;
    }

    /**
     * 当前生效检索策略名（无配置返回 null）。
     *
     * @return 策略名
     */
    private String retrievalStrategyName() {
        if (retrievalProperties == null) {
            return null;
        }
        RetrievalStrategy strategy = retrievalProperties.getStrategy();
        return strategy == null ? null : strategy.name();
    }

    /**
     * 当前生效融合策略名（无配置返回 null）。
     *
     * @return 融合策略名
     */
    private String retrievalFusionName() {
        if (retrievalProperties == null) {
            return null;
        }
        FusionStrategy fusion = retrievalProperties.effectiveFusion();
        return fusion == null ? null : fusion.name();
    }

    /**
     * 当前生效重排阈值（无配置返回 null）。
     *
     * @return 阈值
     */
    private Double retrievalThreshold() {
        return retrievalProperties == null ? null : retrievalProperties.safeThreshold();
    }

    /**
     * 各检索源召回数（问答链路只能看到引用，按"引用数"记一个总量）。
     *
     * @param chunks 引用分片
     * @return JSON 或 null
     */
    private String sourcesJson(List<RagChunk> chunks) {
        if (chunks == null || chunks.isEmpty()) {
            return null;
        }
        // 问答链路的引用不区分来源（只有融合后的 score），按引用总量记录，避免写出误导性的 vector=0/bm25=0
        return "{\"citations\":" + chunks.size() + "}";
    }
}
