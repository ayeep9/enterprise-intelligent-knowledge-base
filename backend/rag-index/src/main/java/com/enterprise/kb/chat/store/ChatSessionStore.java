package com.enterprise.kb.chat.store;

import com.enterprise.kb.chat.model.ChatMessage;
import com.enterprise.kb.chat.model.ChatSession;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 会话存储（Redis）—— 阶段8 能力①的落地实现。
 *
 * <p><b>数据结构</b></p>
 * <pre>
 *   kb:chat:session:{id}            String  会话元数据（JSON）
 *   kb:chat:session:{id}:messages   List    消息（尾部为最新）
 *   kb:chat:user:{userId}:sessions  ZSet    用户会话索引（score = 更新时间，便于倒序分页）
 * </pre>
 *
 * <p><b>为什么用 List 存消息而不是 ZSet / Hash</b>：消息天然是"尾部追加 + 按区间读取"，
 * List 的 {@code RPUSH} + {@code LRANGE -N -1} 正好对应，且 {@code LTRIM} 一句就能把
 * 上限裁掉（Hash 做不到按时间裁，ZSet 要多维护一个 score）。</p>
 *
 * <p><b>所有 key 都带 TTL</b>：Redis 的淘汰策略配的是 {@code volatile-lru}，
 * 只有带过期时间的键才允许被淘汰；反过来，"所有 key 必须有 TTL"这条约定
 * 也让存储不会无限增长——会话过期即整体消失，不需要清理任务。</p>
 *
 * <p><b>会话隔离</b>：每个读取入口都要求传入 userId，{@link #require} 会同时校验存在性与归属，
 * 不存在报 60001、不属于当前用户报 60002。所有会话ID 为 UUID，
 * 不可枚举，避免"猜ID读别人会话"。</p>
 *
 * <p><b>Redis 故障的语义</b>：会话是对话功能的必需品（没有会话就没有多轮上下文），
 * 因此读写失败不静默降级，而是包成 {@code 10007} 抛出——
 * 这与"检索缓存失败按未命中处理"不同，因为那只是加速手段。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ChatSessionStore {

    private static final String SESSION_KEY_PREFIX = "kb:chat:session:";
    private static final String MESSAGES_SUFFIX = ":messages";
    private static final String USER_SESSIONS_PREFIX = "kb:chat:user:";
    private static final String USER_SESSIONS_SUFFIX = ":sessions";

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    /** 会话有效期（天） */
    @Value("${kb.chat.session-ttl-days:7}")
    private long sessionTtlDays;

    /** 单个会话保留的消息条数上限 */
    @Value("${kb.chat.max-messages:200}")
    private int maxMessages;

    /** 上下文窗口：送入规划器的最近消息条数 */
    @Value("${kb.chat.context-window-messages:6}")
    private int contextWindowMessages;

    /** 上下文窗口的字符上限 */
    @Value("${kb.chat.context-window-chars:2000}")
    private int contextWindowChars;

    /** 会话列表最多返回条数 */
    @Value("${kb.chat.max-sessions-per-user:50}")
    private int maxSessionsPerUser;

    // ==================================================================
    // 会话
    // ==================================================================

    /**
     * 新建会话。
     *
     * @param userId 用户ID
     * @param title  标题（可为空，默认"新会话"，首个问题会自动成为标题）
     * @param mode   Agent 模式
     * @return 会话
     */
    public ChatSession create(Long userId, String title, String mode) {
        String id = UUID.randomUUID().toString().replace("-", "");
        ChatSession session = ChatSession.create(id, userId, title, mode);
        writeSession(session);
        log.info("创建会话 | sessionId={} | userId={} | 模式={}", id, userId, mode);
        return session;
    }

    /**
     * 读取会话（不校验归属）。
     *
     * @param sessionId 会话ID
     * @return 会话；不存在返回空
     */
    public Optional<ChatSession> find(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        try {
            String json = redisTemplate.opsForValue().get(SESSION_KEY_PREFIX + sessionId);
            return json == null || json.isBlank()
                    ? Optional.empty()
                    : Optional.of(objectMapper.readValue(json, ChatSession.class));
        } catch (Exception ex) {
            throw unavailable("读取会话失败", ex);
        }
    }

    /**
     * 读取会话并校验归属（会话隔离的唯一入口）。
     *
     * @param sessionId 会话ID
     * @param userId    当前用户ID
     * @return 会话
     * @throws BusinessException 会话不存在（60001）或不属于该用户（60002）
     */
    public ChatSession require(String sessionId, Long userId) {
        ChatSession session = find(sessionId)
                .orElseThrow(() -> new BusinessException(ResultCode.CHAT_SESSION_NOT_FOUND));
        if (!Objects.equals(session.userId(), userId)) {
            log.warn("越权访问会话 | sessionId={} | 归属用户={} | 当前用户={}",
                    sessionId, session.userId(), userId);
            throw new BusinessException(ResultCode.CHAT_SESSION_ACCESS_DENIED);
        }
        return session;
    }

    /**
     * 列出用户的会话（按更新时间倒序）。
     *
     * @param userId 用户ID
     * @return 会话列表
     */
    public List<ChatSession> listOf(Long userId) {
        String indexKey = userSessionsKey(userId);
        try {
            Set<String> ids = redisTemplate.opsForZSet().reverseRange(indexKey, 0,
                    Math.max(1, maxSessionsPerUser) - 1L);
            if (ids == null || ids.isEmpty()) {
                return List.of();
            }
            List<ChatSession> sessions = new ArrayList<>(ids.size());
            for (String id : ids) {
                find(id).ifPresent(sessions::add);
            }
            return sessions;
        } catch (Exception ex) {
            throw unavailable("读取会话列表失败", ex);
        }
    }

    /**
     * 重命名会话。
     *
     * @param sessionId 会话ID
     * @param userId    用户ID
     * @param title     新标题
     * @return 更新后的会话
     */
    public ChatSession rename(String sessionId, Long userId, String title) {
        ChatSession updated = require(sessionId, userId).renamed(title);
        writeSession(updated);
        return updated;
    }

    /**
     * 删除会话（含消息）。
     *
     * @param sessionId 会话ID
     * @param userId    用户ID
     */
    public void delete(String sessionId, Long userId) {
        require(sessionId, userId);
        try {
            redisTemplate.delete(List.of(sessionKey(sessionId), messagesKey(sessionId)));
            redisTemplate.opsForZSet().remove(userSessionsKey(userId), sessionId);
            log.info("删除会话 | sessionId={} | userId={}", sessionId, userId);
        } catch (Exception ex) {
            throw unavailable("删除会话失败", ex);
        }
    }

    /**
     * 清空会话消息（保留会话本身）。
     *
     * @param sessionId 会话ID
     * @param userId    用户ID
     * @return 清空后的会话
     */
    public ChatSession clearMessages(String sessionId, Long userId) {
        ChatSession cleared = require(sessionId, userId).cleared();
        try {
            redisTemplate.delete(messagesKey(sessionId));
            writeSession(cleared);
            log.info("清空会话消息 | sessionId={} | userId={}", sessionId, userId);
            return cleared;
        } catch (Exception ex) {
            throw unavailable("清空会话消息失败", ex);
        }
    }

    // ==================================================================
    // 消息
    // ==================================================================

    /**
     * 追加消息，并按上限裁剪历史。
     *
     * @param sessionId 会话ID
     * @param message   消息
     */
    public void appendMessage(String sessionId, ChatMessage message) {
        String key = messagesKey(sessionId);
        try {
            redisTemplate.opsForList().rightPush(key, objectMapper.writeValueAsString(message));
            // 只保留最新 maxMessages 条：LTRIM 保留尾部区间即可，不需要先查长度
            redisTemplate.opsForList().trim(key, -Math.max(1, maxMessages), -1);
            redisTemplate.expire(key, sessionTtl());
        } catch (Exception ex) {
            throw unavailable("写入会话消息失败", ex);
        }
    }

    /**
     * 更新会话元数据（消息计数、最后提问、更新时间）。
     *
     * @param session 会话
     */
    public void updateSession(ChatSession session) {
        writeSession(session);
    }

    /**
     * 读取最近的消息（按时间正序返回）。
     *
     * @param sessionId 会话ID
     * @param limit     条数
     * @return 消息列表
     */
    public List<ChatMessage> messages(String sessionId, int limit) {
        int size = Math.max(1, limit);
        try {
            List<String> raw = redisTemplate.opsForList().range(messagesKey(sessionId), -size, -1);
            if (raw == null || raw.isEmpty()) {
                return List.of();
            }
            List<ChatMessage> messages = new ArrayList<>(raw.size());
            for (String json : raw) {
                try {
                    messages.add(objectMapper.readValue(json, ChatMessage.class));
                } catch (Exception ex) {
                    log.debug("会话消息解析失败（跳过） | sessionId={} | 原因={}", sessionId, ex.getMessage());
                }
            }
            return messages;
        } catch (Exception ex) {
            throw unavailable("读取会话消息失败", ex);
        }
    }

    /**
     * 构造上下文窗口：按"条数上限 + 字符上限"双重截断，防止上下文膨胀。
     *
     * <p>两个上限都必要：只限条数挡不住"一条消息几万字"，
     * 只限字符则可能把最近几轮全裁掉只剩半条。策略是<b>先按条数取最近 N 条，
     * 再从最旧开始丢直到总字符数落入上限</b>——保证留下的永远是最近的内容。</p>
     *
     * @param sessionId 会话ID
     * @return 上下文消息（按时间正序，最旧在前）
     */
    public List<ChatMessage> contextWindow(String sessionId) {
        List<ChatMessage> recent = messages(sessionId, Math.max(1, contextWindowMessages));
        if (recent.isEmpty()) {
            return List.of();
        }
        int total = recent.stream().mapToInt(message -> length(message.content())).sum();
        int from = 0;
        // 直接按配置的字符上限裁剪：不再额外设"最小 200 字"的下限——
        // 下限会让配置里写的小值被静默忽略（测试与调参都会因此误判），
        // 配置就该按字面生效，不合理由使用者自己承担
        while (from < recent.size() - 1 && total > Math.max(1, contextWindowChars)) {
            total -= length(recent.get(from).content());
            from++;
        }
        return List.copyOf(recent.subList(from, recent.size()));
    }

    /**
     * 统计会话消息条数。
     *
     * @param sessionId 会话ID
     * @return 条数
     */
    public int messageCount(String sessionId) {
        try {
            Long size = redisTemplate.opsForList().size(messagesKey(sessionId));
            return size == null ? 0 : size.intValue();
        } catch (Exception ex) {
            throw unavailable("统计会话消息失败", ex);
        }
    }

    // ==================================================================
    // 内部
    // ==================================================================

    /**
     * 写入会话元数据并刷新 TTL 与用户索引。
     *
     * @param session 会话
     */
    private void writeSession(ChatSession session) {
        try {
            redisTemplate.opsForValue().set(sessionKey(session.id()),
                    objectMapper.writeValueAsString(session), sessionTtl());
            String indexKey = userSessionsKey(session.userId());
            redisTemplate.opsForZSet().add(indexKey, session.id(), updatedScore(session));
            redisTemplate.expire(indexKey, sessionTtl());
        } catch (Exception ex) {
            throw unavailable("写入会话失败", ex);
        }
    }

    /**
     * 会话更新时间对应的 ZSet 分值（epoch 毫秒）。
     *
     * @param session 会话
     * @return 分值
     */
    private long updatedScore(ChatSession session) {
        LocalDateTime updated = session.updatedAt() == null ? LocalDateTime.now() : session.updatedAt();
        return updated.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    /**
     * 统一的"存储不可用"异常构造。
     *
     * @param action 动作描述
     * @param cause  原始异常
     * @return 业务异常（10007）
     */
    private BusinessException unavailable(String action, Exception cause) {
        log.error("会话存储异常 | 动作={} | 原因={}", action, cause.getMessage(), cause);
        return new BusinessException(ResultCode.CACHE_UNAVAILABLE, action + "：" + ResultCode.CACHE_UNAVAILABLE.getMessage());
    }

    /**
     * 文本长度（null 安全）。
     *
     * @param text 文本
     * @return 长度
     */
    private int length(String text) {
        return text == null ? 0 : text.length();
    }

    /**
     * 会话 key。
     *
     * @param sessionId 会话ID
     * @return key
     */
    private String sessionKey(String sessionId) {
        return SESSION_KEY_PREFIX + sessionId;
    }

    /**
     * 消息列表 key。
     *
     * @param sessionId 会话ID
     * @return key
     */
    private String messagesKey(String sessionId) {
        return SESSION_KEY_PREFIX + sessionId + MESSAGES_SUFFIX;
    }

    /**
     * 用户会话索引 key。
     *
     * @param userId 用户ID
     * @return key
     */
    private String userSessionsKey(Long userId) {
        return USER_SESSIONS_PREFIX + userId + USER_SESSIONS_SUFFIX;
    }

    /**
     * 会话 TTL。
     *
     * @return TTL
     */
    private Duration sessionTtl() {
        return Duration.ofDays(Math.max(1, sessionTtlDays));
    }
}
