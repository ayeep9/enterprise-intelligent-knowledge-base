package com.enterprise.kb.document.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.enterprise.kb.common.entity.BaseEntity;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

import java.time.LocalDateTime;

/**
 * 文档元数据实体，对应表 {@code kb_document}。
 *
 * <p>只存元数据，文件本体在对象存储中，通过 {@code bucket + objectKey} 定位。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@ToString(callSuper = true)
@TableName("kb_document")
public class KbDocument extends BaseEntity {

    private static final long serialVersionUID = 1L;

    /** 解析状态：待解析 */
    public static final int STATUS_PENDING = 0;

    /** 解析状态：解析中 */
    public static final int STATUS_PARSING = 1;

    /** 解析状态：解析成功 */
    public static final int STATUS_SUCCESS = 2;

    /** 解析状态：解析失败 */
    public static final int STATUS_FAILED = 3;

    /**
     * 解析状态：死信（解析多次失败或崩溃补偿耗尽重试预算）。
     *
     * <p>与「解析失败」的区别：失败仍可通过重新触发解析自动重试；死信表示
     * 已达到最大尝试次数，必须人工「重置重试」归还重试预算后才能继续。</p>
     */
    public static final int STATUS_DEAD = 4;

    /** 所属知识库ID */
    private Long kbId;

    /** 原始文件名（含扩展名） */
    private String fileName;

    /** 扩展名（小写，不含点） */
    private String fileExt;

    /** MIME 类型 */
    private String contentType;

    /** 文件大小（字节） */
    private Long fileSize;

    /** 文件内容 MD5（秒传与去重依据） */
    private String fileMd5;

    /** 所在存储桶 */
    private String bucket;

    /** 对象键 */
    private String objectKey;

    /** 解析状态：0=待解析，1=解析中，2=解析成功，3=解析失败 */
    private Integer status;

    /** 切片数量（阶段4 填充） */
    private Integer chunkCount;

    /** 解析失败原因 */
    private String errorMsg;

    /** 上传人用户ID */
    private Long uploaderId;

    /** 备注 */
    private String remark;

    /**
     * 【P6-02/D7】软删除时间（回收站保留期的计算基准）。
     *
     * <p>为什么单独一列而不是复用 {@code update_time}：{@code update_time} 会被任意
     * 后续更新刷新（重命名、重新解析等），用它当保留期起点会让"本该过期"的回收站
     * 数据被无限续期，或反过来提前清理。恢复文档时该列置空。</p>
     */
    private LocalDateTime deleteTime;
}
