package com.enterprise.kb.async.dto;

import com.enterprise.kb.async.constant.AsyncTaskResourceType;
import com.enterprise.kb.async.constant.AsyncTaskType;
import com.enterprise.kb.async.entity.KbAsyncTask;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;

/**
 * 【P2-26】任务列表项。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
public class AsyncTaskResponse {

    /** 任务ID */
    private final String taskId;

    /** 任务类型码 */
    private final String taskType;

    /** 任务类型展示名 */
    private final String taskTypeName;

    /** 关联知识库ID */
    private final Long kbId;

    /** 【P2-28】绑定资源类型：KB/DOC/VECTOR_DL；null=全局任务（仅管理员可见） */
    private final String resourceType;

    /** 【P2-28】绑定资源类型展示名 */
    private final String resourceTypeName;

    /** 【P2-28】绑定资源ID（kbId 或 docId） */
    private final Long resourceId;

    /** 状态 */
    private final String status;

    /** 总条目数 */
    private final Integer totalCount;

    /** 已完成条目数 */
    private final Integer processedCount;

    /** 失败条目数 */
    private final Integer failedCount;

    /** 进度百分比 */
    private final Integer progressPercent;

    /** 创建人 */
    private final String createBy;

    /** 创建时间 */
    private final LocalDateTime createTime;

    /** 结束时间 */
    private final LocalDateTime endTime;

    /**
     * 由实体转换。
     *
     * @param entity 任务实体
     * @return 列表项
     */
    public static AsyncTaskResponse of(KbAsyncTask entity) {
        return AsyncTaskResponse.builder()
                .taskId(entity.getTaskId())
                .taskType(entity.getTaskType())
                .taskTypeName(AsyncTaskType.displayName(entity.getTaskType()))
                .kbId(entity.getKbId())
                .resourceType(entity.getResourceType())
                .resourceTypeName(AsyncTaskResourceType.displayName(entity.getResourceType()))
                .resourceId(entity.getResourceId())
                .status(entity.getStatus())
                .totalCount(entity.getTotalCount())
                .processedCount(entity.getProcessedCount())
                .failedCount(entity.getFailedCount())
                .progressPercent(entity.getProgressPercent())
                .createBy(entity.getCreateBy())
                .createTime(entity.getCreateTime())
                .endTime(entity.getEndTime())
                .build();
    }
}
