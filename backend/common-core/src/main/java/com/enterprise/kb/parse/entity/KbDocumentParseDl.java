package com.enterprise.kb.parse.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 【P2-16】文档解析死信（超过最大重试次数后归档，等待人工处理）。
 *
 * <p><b>为什么必须有它</b>：重试如果只有"次数上限"而没有独立载体，超限任务就只剩两种结局——
 * 要么悄悄消失（任务表里状态不明），要么永远留在队列里反复失败。落成独立的死信记录后：
 * 现场（错误摘要 + 完整堆栈）被保留，运维能在后台列表里看到"哪些文档彻底解析不了"，
 * 并支持一键重试（删除死信记录 + 复活任务）。</p>
 *
 * <p><b>与任务表的关系</b>：死信不是新任务，而是原任务（{@link KbDocumentParseTask}）的归档入口，
 * 因此这里冗余保存 {@code task_id}/{@code retry_count}/{@code max_retry}，
 * 即使原任务行被后续清理，死信仍能独立表达"这个文档试了多少次、为什么失败"。</p>
 *
 * <p><b>幂等来源</b>：唯一键 {@code uk_parse_dl_doc(doc_id)} —— 一个文档同时只有一条死信，
 * 防止反复重试失败造成死信堆积。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@ToString
@TableName("kb_document_parse_dl")
public class KbDocumentParseDl implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 主键（雪花ID） */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 原任务ID */
    private Long taskId;

    /** 文档ID（唯一键） */
    private Long docId;

    /** 所属知识库ID（冗余） */
    private Long kbId;

    /** 进入死信时已重试次数 */
    private Integer retryCount;

    /** 进入死信时的最大重试次数 */
    private Integer maxRetry;

    /** 失败原因（含重试次数说明） */
    private String errorMsg;

    /** 失败堆栈（完整现场） */
    private String errorStack;

    /** 创建时间 */
    private LocalDateTime createTime;

    /** 更新时间 */
    private LocalDateTime updateTime;
}
