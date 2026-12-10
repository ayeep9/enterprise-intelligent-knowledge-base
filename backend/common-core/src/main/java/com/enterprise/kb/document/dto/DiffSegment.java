package com.enterprise.kb.document.dto;

import lombok.Builder;
import lombok.Getter;

/**
 * 【P2-25】diff 分段。
 *
 * <p>{@code type} 取值与需求文档一致（小写）：{@code added}（右侧新增）、
 * {@code removed}（左侧删除）、{@code unchanged}（两侧一致）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
public class DiffSegment {

    /** 新增：仅右版本有 */
    public static final String TYPE_ADDED = "added";

    /** 删除：仅左版本有 */
    public static final String TYPE_REMOVED = "removed";

    /** 不变：两侧一致 */
    public static final String TYPE_UNCHANGED = "unchanged";

    /** 标记类型：added / removed / unchanged */
    private final String type;

    /** 该段文本（按段落切分后的原文，可能多段以换行拼接） */
    private final String text;

    /** 段落在左版本中的起始行号（1 起，不存在为 null） */
    private final Integer leftLine;

    /** 段落在右版本中的起始行号（1 起，不存在为 null） */
    private final Integer rightLine;

    /**
     * 由段落与类型构建分段。
     *
     * @param type      类型
     * @param text      文本
     * @param leftLine  左行号（可空）
     * @param rightLine 右行号（可空）
     * @return 分段
     */
    public static DiffSegment of(String type, String text, Integer leftLine, Integer rightLine) {
        return DiffSegment.builder().type(type).text(text).leftLine(leftLine).rightLine(rightLine).build();
    }
}
