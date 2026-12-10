package com.enterprise.kb.chat;

import com.enterprise.kb.chat.model.ChatMessage;
import com.enterprise.kb.chat.model.ChatSession;
import com.enterprise.kb.chat.store.ChatSessionStore;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.List;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 会话存储测试（TestContainers 起真实 Redis）。
 *
 * <p><b>为什么必须用真实 Redis</b>：本类验证的核心恰恰是 Redis 的<b>数据结构语义</b>——
 * List 的区间读取与 LTRIM 裁剪、ZSet 的排序、TTL 是否真的被设置。
 * 用嵌入式替身（比如 Map 模拟）只能验证"我的代码把值放进去了"，
 * 而这些语义正是最容易写错、且错了以后最难发现的部分。</p>
 *
 * <p>同时把两条硬约定变成断言：<b>会话隔离</b>（60001/60002）与
 * <b>所有 key 必须带 TTL</b>（Redis 侧配置的是 volatile-lru，没有 TTL 的键永不被淘汰）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Testcontainers
@org.junit.jupiter.api.Tag("integration")
class ChatSessionStoreTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
            .withExposedPorts(6379);

    private static LettuceConnectionFactory connectionFactory;
    private static StringRedisTemplate redisTemplate;

    private ChatSessionStore store;

    @BeforeAll
    static void initRedis() {
        connectionFactory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        connectionFactory.afterPropertiesSet();
        redisTemplate = new StringRedisTemplate(connectionFactory);
        redisTemplate.afterPropertiesSet();
    }

    @AfterAll
    static void closeRedis() {
        if (connectionFactory != null) {
            connectionFactory.destroy();
        }
    }

    @BeforeEach
    void setUp() {
        Objects.requireNonNull(redisTemplate.getConnectionFactory()).getConnection().serverCommands().flushAll();
        ObjectMapper mapper = JsonMapper.builder().addModule(new JavaTimeModule()).build();
        store = new ChatSessionStore(redisTemplate, mapper);
        ReflectionTestUtils.setField(store, "sessionTtlDays", 7L);
        ReflectionTestUtils.setField(store, "maxMessages", 200);
        ReflectionTestUtils.setField(store, "contextWindowMessages", 6);
        ReflectionTestUtils.setField(store, "contextWindowChars", 2000);
        ReflectionTestUtils.setField(store, "maxSessionsPerUser", 50);
    }

    // ==================================================================
    // 基本 CRUD
    // ==================================================================

    @Test
    @DisplayName("创建会话后应能读回，且初始消息数为 0")
    void shouldCreateAndFindSession() {
        ChatSession created = store.create(1L, "年假咨询", "local");

        assertThat(created.id()).isNotBlank();
        ChatSession loaded = store.find(created.id()).orElseThrow();
        assertThat(loaded.userId()).isEqualTo(1L);
        assertThat(loaded.title()).isEqualTo("年假咨询");
        assertThat(loaded.mode()).isEqualTo("local");
        assertThat(loaded.messageCount()).isZero();
        assertThat(loaded.createdAt()).isNotNull();
    }

    @Test
    @DisplayName("会话应按更新时间倒序排列，最近提问的排在最前")
    void shouldListSessionsByUpdatedAtDesc() {
        ChatSession first = store.create(1L, "会话一", "local");
        ChatSession second = store.create(1L, "会话二", "local");

        store.updateSession(store.require(first.id(), 1L).touched("年假有几天", "local"));

        List<ChatSession> sessions = store.listOf(1L);
        assertThat(sessions).hasSize(2);
        assertThat(sessions.get(0).id()).as("刚更新的会话应排最前").isEqualTo(first.id());
        assertThat(sessions.get(1).id()).isEqualTo(second.id());
    }

    @Test
    @DisplayName("重命名应生效，且首个问题会自动成为默认标题")
    void shouldRenameAndAutoTitle() {
        ChatSession session = store.create(1L, null, "local");
        assertThat(session.title()).isEqualTo(ChatSession.DEFAULT_TITLE);

        ChatSession touched = store.require(session.id(), 1L).touched("采购合同里的金额是多少", "local");
        store.updateSession(touched);
        assertThat(store.find(session.id()).orElseThrow().title())
                .as("首个问题自动成为标题，会话列表才有信息量")
                .isEqualTo("采购合同里的金额是多少");

        store.rename(session.id(), 1L, "合同咨询");
        assertThat(store.find(session.id()).orElseThrow().title()).isEqualTo("合同咨询");
    }

    @Test
    @DisplayName("删除会话应同时清掉消息与用户索引")
    void shouldDeleteSessionWithMessages() {
        ChatSession session = store.create(1L, "待删除", "local");
        store.appendMessage(session.id(), ChatMessage.user("m1", session.id(), "你好"));

        store.delete(session.id(), 1L);

        assertThat(store.find(session.id())).isEmpty();
        assertThat(store.listOf(1L)).isEmpty();
        assertThat(store.messageCount(session.id())).isZero();
    }

    // ==================================================================
    // 会话隔离
    // ==================================================================

    @Test
    @DisplayName("访问不存在的会话应报 60001")
    void shouldRejectUnknownSession() {
        assertThatThrownBy(() -> store.require("not-exist", 1L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.CHAT_SESSION_NOT_FOUND.getCode());
    }

    @Test
    @DisplayName("访问他人的会话应报 60002，且不能通过列表绕过")
    void shouldIsolateSessionsBetweenUsers() {
        ChatSession mine = store.create(1L, "我的会话", "local");
        store.appendMessage(mine.id(), ChatMessage.user("m1", mine.id(), "机密问题"));

        assertThatThrownBy(() -> store.require(mine.id(), 2L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.CHAT_SESSION_ACCESS_DENIED.getCode());
        assertThat(store.listOf(2L)).as("别人的会话不应出现在我的列表里").isEmpty();
        assertThatThrownBy(() -> store.delete(mine.id(), 2L)).isInstanceOf(BusinessException.class);
        assertThat(store.find(mine.id())).as("越权删除必须失败且不产生副作用").isPresent();
    }

    // ==================================================================
    // 消息与上下文窗口
    // ==================================================================

    @Test
    @DisplayName("消息应按写入顺序读取（最旧在前）")
    void shouldReadMessagesInChronologicalOrder() {
        ChatSession session = store.create(1L, "顺序", "local");
        store.appendMessage(session.id(), ChatMessage.user("m1", session.id(), "第一问"));
        store.appendMessage(session.id(), ChatMessage.assistant("m2", session.id(), "第一答",
                "local", List.of(), List.of(), List.of(), 1, 10L, null));
        store.appendMessage(session.id(), ChatMessage.user("m3", session.id(), "第二问"));

        List<ChatMessage> messages = store.messages(session.id(), 10);
        assertThat(messages).hasSize(3);
        assertThat(messages.get(0).content()).isEqualTo("第一问");
        assertThat(messages.get(2).content()).isEqualTo("第二问");
        assertThat(messages.get(1).role()).isEqualTo(ChatMessage.Role.ASSISTANT);
    }

    @Test
    @DisplayName("消息条数超过上限应裁掉最旧的，且计数同步")
    void shouldTrimOldestMessagesBeyondCap() {
        ReflectionTestUtils.setField(store, "maxMessages", 3);
        ChatSession session = store.create(1L, "裁剪", "local");
        for (int i = 1; i <= 5; i++) {
            store.appendMessage(session.id(), ChatMessage.user("m" + i, session.id(), "第 " + i + " 问"));
        }

        List<ChatMessage> messages = store.messages(session.id(), 10);
        assertThat(messages).hasSize(3);
        assertThat(messages).extracting(ChatMessage::content)
                .as("保留的应是最新的三条")
                .containsExactly("第 3 问", "第 4 问", "第 5 问");
        assertThat(store.messageCount(session.id())).isEqualTo(3);
    }

    @Test
    @DisplayName("上下文窗口应按条数与字符双重截断，且保留最新的内容")
    void shouldTruncateContextWindowByCountAndChars() {
        ReflectionTestUtils.setField(store, "contextWindowMessages", 6);
        ReflectionTestUtils.setField(store, "contextWindowChars", 60);
        ChatSession session = store.create(1L, "窗口", "local");
        for (int i = 1; i <= 5; i++) {
            // 每条 30 字：字符上限 60 只放得下最近两条
            store.appendMessage(session.id(), ChatMessage.user("m" + i, session.id(), "第" + i + "问".repeat(1) + "x".repeat(26)));
        }

        List<ChatMessage> window = store.contextWindow(session.id());
        assertThat(window).hasSize(2);
        assertThat(window.get(window.size() - 1).content()).startsWith("第5问");
        assertThat(window.stream().mapToInt(message -> message.content().length()).sum())
                .as("上下文总字符数必须落在上限内，防止上下文膨胀")
                .isLessThanOrEqualTo(60);
    }

    @Test
    @DisplayName("清空会话只删消息，会话本身与标题保留")
    void shouldClearMessagesOnly() {
        ChatSession session = store.create(1L, "待清空", "local");
        store.appendMessage(session.id(), ChatMessage.user("m1", session.id(), "第一问"));
        store.appendMessage(session.id(), ChatMessage.assistant("m2", session.id(), "第一答",
                "local", List.of(), List.of(), List.of(), 1, 10L, null));

        ChatSession cleared = store.clearMessages(session.id(), 1L);

        assertThat(cleared.messageCount()).isZero();
        assertThat(cleared.lastQuestion()).isNull();
        ChatSession reloaded = store.find(session.id()).orElseThrow();
        assertThat(reloaded.title()).as("清空上下文不应丢掉会话").isEqualTo("待清空");
        assertThat(store.messages(session.id(), 10)).isEmpty();
    }

    // ==================================================================
    // TTL 约定
    // ==================================================================

    @Test
    @DisplayName("会话 key 与消息 key 都必须带 TTL（Redis 配置为 volatile-lru，无 TTL 的键永不淘汰）")
    void everyKeyShouldHaveTtl() {
        ChatSession session = store.create(1L, "TTL", "local");
        store.appendMessage(session.id(), ChatMessage.user("m1", session.id(), "你好"));

        assertThat(redisTemplate.getExpire("kb:chat:session:" + session.id()))
                .as("会话 key 必须有过期时间").isPositive();
        assertThat(redisTemplate.getExpire("kb:chat:session:" + session.id() + ":messages"))
                .as("消息 key 必须有过期时间").isPositive();
        assertThat(redisTemplate.getExpire("kb:chat:user:1:sessions"))
                .as("用户会话索引必须有过期时间").isPositive();
    }
}
