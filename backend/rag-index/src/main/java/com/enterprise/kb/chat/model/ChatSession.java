package com.enterprise.kb.chat.model;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDateTime;

/**
 * 对话会话。
 *
 * <p><b>为什么会话是 Redis 里的记录而不是 MySQL 表</b>：会话是"高频读写、按时间滚动的短期数据"，
 * 每次提问都要读写上下文，且到期即可整体回收。放进关系库会立刻带来
 * 两张新表、两个 Mapper、一套分页与清理任务，而它们的价值只剩"能被 SQL 查询"。
 * 用 Redis 承载既满足"会话持久化"（AOF + 命名卷，重启不丢），
 * 又完全符合本阶段"禁止修改存量数据库表、新增改动最小"的约束。</p>
 *
 * <p><b>为什么 id 是 UUID 而不是雪花ID</b>：会话数据不在数据库里，没有主键自增的需求；
 * 而 UUID 不可枚举——会话接口的隔离完全依赖 id + userId 校验，
 * 可枚举的连续 ID 会额外增加"猜别人的会话"的风险面。</p>
 *
 * @param id           会话ID（UUID，去连字符）
 * @param userId       归属用户ID（会话隔离的依据）
 * @param title        会话标题（默认取首个问题）
 * @param mode         创建时的 Agent 运行模式（local / llm），便于区分会话的作答能力来源
 * @param lastQuestion 最近一次提问，用于会话列表展示
 * @param messageCount 当前消息条数
 * @param createdAt    创建时间
 * @param updatedAt    最后更新时间（会话列表按它倒序）
 * @author 企业智能知识库项目组
 */
@Schema(description = "对话会话")
public record ChatSession(String id,
                          @Schema(description = "归属用户ID") Long userId,
                          @Schema(description = "会话标题") String title,
                          @Schema(description = "创建时的 Agent 模式") String mode,
                          @Schema(description = "最近一次提问") String lastQuestion,
                          @Schema(description = "消息条数") int messageCount,
                          @Schema(description = "创建时间") LocalDateTime createdAt,
                          @Schema(description = "更新时间") LocalDateTime updatedAt) {

    /** 未命名会话的默认标题 */
    public static final String DEFAULT_TITLE = "新会话";

    /** 标题最大长度（超出截断，避免列表被长问题撑坏） */
    public static final int MAX_TITLE_LENGTH = 30;

    /**
     * 新建会话。
     *
     * @param id    会话ID
     * @param userId 用户ID
     * @param title  标题（可为空）
     * @param mode   Agent 模式
     * @return 会话
     */
    public static ChatSession create(String id, Long userId, String title, String mode) {
        LocalDateTime now = LocalDateTime.now();
        return new ChatSession(id, userId, normalizeTitle(title), mode, null, 0, now, now);
    }

    /**
     * 追加一次问答后的会话状态（消息计数 +1、更新最后提问与时间）。
     *
     * @param question 本次提问
     * @param mode     本次运行的 Agent 模式
     * @return 更新后的会话
     */
    public ChatSession touched(String question, String mode) {
        String title = this.title;
        if ((title == null || title.isBlank() || DEFAULT_TITLE.equals(title)) && question != null) {
            // 首个问题自动成为标题：会话列表里"新会话/新会话/新会话"没有任何信息量
            title = normalizeTitle(question);
        }
        return new ChatSession(id, userId, title, mode == null ? this.mode : mode, question,
                messageCount + 1, createdAt, LocalDateTime.now());
    }

    /**
     * 重命名。
     *
     * @param newTitle 新标题
     * @return 更新后的会话
     */
    public ChatSession renamed(String newTitle) {
        return new ChatSession(id, userId, normalizeTitle(newTitle), mode, lastQuestion,
                messageCount, createdAt, LocalDateTime.now());
    }

    /**
     * 清空消息后的会话状态。
     *
     * @return 更新后的会话
     */
    public ChatSession cleared() {
        return new ChatSession(id, userId, title, mode, null, 0, createdAt, LocalDateTime.now());
    }

    /**
     * 规范化标题。
     *
     * @param title 原始标题
     * @return 规范化后的标题
     */
    private static String normalizeTitle(String title) {
        if (title == null || title.isBlank()) {
            return DEFAULT_TITLE;
        }
        String stripped = title.strip().replaceAll("\\s+", " ");
        return stripped.length() <= MAX_TITLE_LENGTH ? stripped
                : stripped.substring(0, MAX_TITLE_LENGTH) + "…";
    }
}
