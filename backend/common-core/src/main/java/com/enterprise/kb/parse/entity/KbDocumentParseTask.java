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
 * 【P2-16】文档解析任务（调度器管理的任务态）。
 *
 * <p><b>它解决什么问题</b>：P2-16 之前"文档解析"只有两条线索——文档表上的
 * {@code status} 与 Redis 里的尝试计数。于是：看不到排队/运行/失败/超时/死信的明细，
 * 重试没有退避与上限的可配置化，进程重启后线程池里的排队任务整体丢失。
 * 本表把任务态落成持久化、可查询、可重试、可审计的一等数据。</p>
 *
 * <p><b>状态机</b>（详见 {@code docs/p2/p2-16-parse-task-scheduler.md}）：</p>
 * <pre>
 *   0 QUEUED ──claim──▶ 1 RUNNING ──成功──▶ 2 SUCCESS
 *      ▲                   │
 *      │                   ├─失败且未达上限──▶ 3 FAILED_RETRY ──到期──▶ 0
 *      │                   ├─执行超时────────▶ 4 TIMEOUT      ──到期──▶ 0
 *      │                   └─达到最大重试次数─▶ 5 DEAD（同时写 kb_document_parse_dl）
 *      └──────────── 人工重试（普通任务 / 死信复活）────────────────┘
 * </pre>
 *
 * <p><b>幂等来源</b>：唯一键 {@code uk_parse_task_doc(doc_id)} —— 一个文档在同一时刻
 * 只允许存在一条任务记录。重复上传、重复入队、重复点击重试都会命中同一行，
 * 因此"同一文档被调度两次"在数据库层面就不可能发生。</p>
 *
 * <p><b>刻意不继承 BaseEntity</b>：本表是任务队列，没有逻辑删除语义
 * （与 {@code kb_vector_delete_dl} 保持一致的取舍），生命周期完全由 {@link #taskStatus} 表达。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@ToString
@TableName("kb_document_parse_task")
public class KbDocumentParseTask implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 状态：排队中（等待调度） */
    public static final int STATUS_QUEUED = 0;

    /** 状态：运行中（已被某个消费者原子抢占） */
    public static final int STATUS_RUNNING = 1;

    /** 状态：成功（解析完成、切片已落库、文档状态已置为解析成功） */
    public static final int STATUS_SUCCESS = 2;

    /** 状态：可重试失败（未达最大重试次数，等待退避后再调度） */
    public static final int STATUS_FAILED_RETRY = 3;

    /** 状态：执行超时（按可重试失败处理，等待退避后再调度） */
    public static final int STATUS_TIMEOUT = 4;

    /** 状态：死信（达到最大重试次数，不再自动重试，只能人工处理） */
    public static final int STATUS_DEAD = 5;

    /** 主键（雪花ID） */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 文档ID（唯一键，一文档一条任务） */
    private Long docId;

    /** 所属知识库ID（冗余，便于按库排查与列表展示） */
    private Long kbId;

    /** 任务状态：0排队 1运行 2成功 3可重试失败 4超时 5死信 */
    private Integer taskStatus;

    /** 当前已重试次数 */
    private Integer retryCount;

    /** 最大重试次数（入队时快照配置，后续改配置不影响存量任务） */
    private Integer maxRetry;

    /** 下次调度执行时间（退避） */
    private LocalDateTime nextExecuteTime;

    /** 最近一次失败原因（摘要，512 字符内） */
    private String errorMsg;

    /** 最近一次失败堆栈（完整现场，供后台详情弹窗排查） */
    private String errorStack;

    /** 本次执行开始时间 */
    private LocalDateTime startedAt;

    /** 本次执行结束时间 */
    private LocalDateTime finishedAt;

    /** 本次执行耗时（毫秒） */
    private Long durationMs;

    /** 创建时间 */
    private LocalDateTime createTime;

    /** 更新时间 */
    private LocalDateTime updateTime;

    /**
     * 是否处于"活跃"状态（任务尚未进入终态）。
     *
     * <p>旧兜底扫描（{@code DocumentParseRecoveryService}）据此判断"该文档是否已被
     * 新调度器接管"，从而只对账没有任务记录的文档，避免两套逻辑同时驱动解析。</p>
     *
     * @return true 表示任务仍在调度器管辖之内
     */
    public boolean isActive() {
        return taskStatus != null
                && (taskStatus == STATUS_QUEUED || taskStatus == STATUS_RUNNING
                || taskStatus == STATUS_FAILED_RETRY || taskStatus == STATUS_TIMEOUT);
    }
}
