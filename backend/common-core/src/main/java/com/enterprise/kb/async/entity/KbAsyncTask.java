package com.enterprise.kb.async.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 【P2-26】异步任务记录（表 {@code kb_async_task}）。
 *
 * <p>与既有"仅存 Redis、7 天过期"的批量任务快照相比，本表是<b>权威的持久化记录</b>：
 * 重启不丢、可按类型/状态/时间/创建人检索、失败原因留存、支持取消与过期清理。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@TableName("kb_async_task")
public class KbAsyncTask {

    /** 任务ID（UUID 去横线，32 位；由业务侧生成后写入，不由数据库自增） */
    @TableId(value = "task_id", type = IdType.INPUT)
    private String taskId;

    /** 任务类型（见 {@code AsyncTaskType}） */
    @TableField("task_type")
    private String taskType;

    /** 关联知识库ID（跨库任务为空） */
    @TableField("kb_id")
    private Long kbId;

    /** 关联文档ID列表（JSON 数组文本，最多保存前若干条，见服务层说明） */
    @TableField("doc_ids")
    private String docIds;

    /**
     * 【P2-28】绑定资源类型：KB / DOC / VECTOR_DL；null = 全局任务（仅管理员可见）。
     *
     * <p>任务一旦创建，资源绑定<b>不可修改</b>（没有更新它的接口/方法）。</p>
     */
    @TableField("resource_type")
    private String resourceType;

    /** 【P2-28】绑定资源ID：resourceType=KB/VECTOR_DL 时为 kbId；DOC 时为 docId；null = 全局任务 */
    @TableField("resource_id")
    private Long resourceId;

    /** 状态：PENDING/RUNNING/SUCCESS/FAILED/CANCELLED */
    private String status;

    /** 总条目数 */
    @TableField("total_count")
    private Integer totalCount;

    /** 已完成条目数（含失败） */
    @TableField("processed_count")
    private Integer processedCount;

    /** 失败条目数 */
    @TableField("failed_count")
    private Integer failedCount;

    /** 进度百分比 0~100 */
    @TableField("progress_percent")
    private Integer progressPercent;

    /** 异常堆栈摘要（截断保存） */
    @TableField("error_summary")
    private String errorSummary;

    /** 创建人用户名 */
    @TableField("create_by")
    private String createBy;

    /** 创建时间 */
    @TableField("create_time")
    private LocalDateTime createTime;

    /** 结束时间（终态才有值） */
    @TableField("end_time")
    private LocalDateTime endTime;

    /** 过期清理时间（创建时间 + {@code kb.async-task.expire-days} 天） */
    @TableField("expire_time")
    private LocalDateTime expireTime;
}
