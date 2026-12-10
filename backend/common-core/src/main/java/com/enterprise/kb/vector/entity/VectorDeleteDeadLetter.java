package com.enterprise.kb.vector.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 向量删除死信（Milvus 删除失败的补偿任务）。
 *
 * <p>文档删除是「MySQL 事务 + Milvus 删除」两段式：事务已提交、向量删除失败时，
 * 若只记日志就会永久残留已删除文档的向量。本表把这类失败落成可重试、可观测、可归档的任务，
 * 由 {@code VectorDeleteRetryService} 按退避间隔补偿。</p>
 *
 * <p><b>刻意不继承 BaseEntity</b>：本表是任务队列，没有逻辑删除语义，
 * 生命周期由 {@link #status} 表达（待重试 / 已成功 / 已归档）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@ToString
@TableName("kb_vector_delete_dl")
public class VectorDeleteDeadLetter implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 状态：待重试 */
    public static final int STATUS_PENDING = 0;

    /** 状态：已成功 */
    public static final int STATUS_SUCCESS = 1;

    /** 状态：已归档（超过最大重试次数，停止重试） */
    public static final int STATUS_ARCHIVED = 2;

    /** 主键（雪花ID） */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 文档ID */
    private Long docId;

    /** 所属知识库ID（冗余，便于排查） */
    private Long kbId;

    /** 对应的切片ID列表（逗号分隔，仅用于追溯；Milvus 侧按 doc_id 过滤删除） */
    private String chunkIds;

    /** 已重试次数 */
    private Integer retryCount;

    /** 最大重试次数 */
    private Integer maxRetry;

    /** 状态：0=待重试，1=已成功，2=已归档 */
    private Integer status;

    /** 最近一次失败原因 */
    private String errorMsg;

    /** 下次可重试时间（退避） */
    private LocalDateTime nextRetryTime;

    /** 创建时间 */
    private LocalDateTime createTime;

    /** 更新时间 */
    private LocalDateTime updateTime;
}
