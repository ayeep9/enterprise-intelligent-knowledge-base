package com.enterprise.kb.rag.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 【P4-03】检索历史异步落库的本地消息表（outbox）。
 *
 * <p><b>为什么需要一张表</b>：检索历史落库失败时要能重试，但重试必须跨请求存活——
 * 请求线程早已返回，内存里的任务丢了就是丢了。outbox 把"待落库的实体 JSON"持久化，
 * 由后台任务按 {@code next_retry_at} 重试；超过最大次数标记 {@code DEAD} 供运维排查。</p>
 *
 * <p><b>为什么存整个实体 JSON 而不是只存 history_id</b>：失败的记录<b>根本没写进主表</b>，
 * 只有一个 id 无法重建内容；存 JSON 才能在重试时原样补偿。</p>
 *
 * <p><b>口径</b>：payload 与 {@code kb_rag_query_history} 一致，<b>不含任何回答正文</b>。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@TableName("kb_rag_history_outbox")
public class KbRagHistoryOutbox {

    /** 主键（雪花ID） */
    @TableId(type = IdType.ASSIGN_ID)
    private Long outboxId;

    /** 对应的检索历史ID（便于排查，可空） */
    private Long historyId;

    /** 待落库的历史实体 JSON */
    private String payloadJson;

    /** 状态：PENDING=待重试 / DEAD=死信 */
    private String status;

    /** 已重试次数 */
    private Integer retryCount;

    /** 最近一次失败原因（截断） */
    private String lastError;

    /** 下次可重试时间 */
    private LocalDateTime nextRetryAt;

    /** 创建时间 */
    private LocalDateTime createTime;

    /** 更新时间 */
    private LocalDateTime updateTime;
}
