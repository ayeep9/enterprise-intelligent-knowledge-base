package com.enterprise.kb.async.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 【P2-27】异步任务告警站内消息（表 {@code kb_async_message}）。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@TableName("kb_async_message")
public class KbAsyncMessage {

    /** 消息ID（雪花ID） */
    @TableId(value = "msg_id", type = IdType.ASSIGN_ID)
    private Long msgId;

    /** 关联异步任务ID（可空：非任务类通知） */
    @TableField("task_id")
    private String taskId;

    /** 消息标题 */
    private String title;

    /** 消息正文（含失败原因摘要等） */
    private String content;

    /** 是否已读：0=未读，1=已读 */
    @TableField("read_flag")
    private Integer readFlag;

    /** 接收人用户ID（任务创建人） */
    @TableField("receiver_id")
    private Long receiverId;

    /** 创建时间 */
    @TableField("create_time")
    private LocalDateTime createTime;
}
