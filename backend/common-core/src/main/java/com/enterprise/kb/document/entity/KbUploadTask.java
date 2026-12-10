package com.enterprise.kb.document.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 分片上传任务实体，对应表 {@code kb_upload_task}。
 *
 * <p>不继承 {@code BaseEntity}：任务记录是一次性的过程数据，
 * 完成后即可物理清理，不需要逻辑删除。</p>
 *
 * <p><b>已上传分片不落库</b>：以对象存储的 listParts 为权威状态，
 * 避免"数据库说有第 3 片、实际存储里没有"这类状态漂移。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@ToString
@TableName("kb_upload_task")
public class KbUploadTask implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 任务状态：进行中 */
    public static final int STATUS_UPLOADING = 0;

    /** 任务状态：已完成 */
    public static final int STATUS_COMPLETED = 1;

    /** 任务状态：已中止 */
    public static final int STATUS_ABORTED = 2;

    /** 任务状态：已过期 */
    public static final int STATUS_EXPIRED = 3;

    /** 主键（雪花ID） */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 目标知识库ID */
    private Long kbId;

    /** 对象存储的分片上传ID */
    private String uploadId;

    /** 存储桶 */
    private String bucket;

    /** 对象键 */
    private String objectKey;

    /** 原始文件名 */
    private String fileName;

    /** 扩展名 */
    private String fileExt;

    /** MIME 类型 */
    private String contentType;

    /** 文件总大小（字节） */
    private Long fileSize;

    /** 文件内容 MD5 */
    private String fileMd5;

    /** 分片大小（字节） */
    private Integer chunkSize;

    /** 分片总数 */
    private Integer totalChunks;

    /** 任务状态：0=进行中，1=已完成，2=已中止，3=已过期 */
    private Integer status;

    /**
     * 【P6-02/D11】是否覆盖上传：1 = 覆盖同 MD5 的存活文档。
     *
     * <p>覆盖意图必须在 {@code checkUpload} 时确定、随任务落库，{@code completeUpload}
     * 再执行软删除——否则进程重启或断点续传后覆盖意图丢失，用户只能"先删再传"。
     * 默认 0（普通上传），命中秒传直接返回已存在文档。</p>
     */
    private Integer overwrite;

    /** 上传人用户ID */
    private Long uploaderId;

    /** 任务过期时间 */
    private LocalDateTime expireTime;

    /** 创建时间 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;

    /** 更新时间 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;

    /** 创建人ID */
    @TableField(fill = FieldFill.INSERT)
    private Long createBy;

    /** 更新人ID */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private Long updateBy;
}
