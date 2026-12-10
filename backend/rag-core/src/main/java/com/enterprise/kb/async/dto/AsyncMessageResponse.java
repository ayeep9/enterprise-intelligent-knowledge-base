package com.enterprise.kb.async.dto;

import com.enterprise.kb.async.entity.KbAsyncMessage;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;

/**
 * 【P2-27】站内消息列表项 / 详情。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
public class AsyncMessageResponse {

    /** 消息ID（字符串返回，避免前端 JS 大整数精度丢失） */
    private final String msgId;

    /** 关联异步任务ID（可空） */
    private final String taskId;

    /** 标题 */
    private final String title;

    /** 正文 */
    private final String content;

    /** 是否已读 */
    private final boolean readFlag;

    /** 接收人ID */
    private final Long receiverId;

    /** 创建时间 */
    private final LocalDateTime createTime;

    /**
     * 由实体转换。
     *
     * @param entity 消息实体
     * @return 响应
     */
    public static AsyncMessageResponse of(KbAsyncMessage entity) {
        return AsyncMessageResponse.builder()
                .msgId(entity.getMsgId() == null ? null : String.valueOf(entity.getMsgId()))
                .taskId(entity.getTaskId())
                .title(entity.getTitle())
                .content(entity.getContent())
                .readFlag(entity.getReadFlag() != null && entity.getReadFlag() == 1)
                .receiverId(entity.getReceiverId())
                .createTime(entity.getCreateTime())
                .build();
    }
}
