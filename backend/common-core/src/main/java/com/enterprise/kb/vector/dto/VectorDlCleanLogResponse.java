package com.enterprise.kb.vector.dto;

import com.enterprise.kb.vector.entity.VectorDlCleanLog;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;

/**
 * 【P2-11】死信清理日志响应。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
public class VectorDlCleanLogResponse {

    /** 日志ID */
    private final Long id;

    /** 触发方式：SCHEDULED / MANUAL */
    private final String triggerType;

    /** 执行状态：COMPLETED / FAILED */
    private final String status;

    /** 清理的成功死信条数 */
    private final Integer deletedSuccess;

    /** 清理的归档死信条数 */
    private final Integer deletedArchived;

    /** 保留的失败/归档死信条数 */
    private final Integer keptFailed;

    /** 候选总数 */
    private final Integer candidateTotal;

    /** 是否被单次上限截断 */
    private final Boolean truncated;

    /** 开始时间 */
    private final LocalDateTime startedAt;

    /** 结束时间 */
    private final LocalDateTime finishedAt;

    /** 耗时（毫秒） */
    private final Long durationMs;

    /** 异常信息 */
    private final String errorMsg;

    /**
     * 由实体构建响应。
     *
     * @param entity 清理日志实体
     * @return 响应对象
     */
    public static VectorDlCleanLogResponse of(VectorDlCleanLog entity) {
        return VectorDlCleanLogResponse.builder()
                .id(entity.getId())
                .triggerType(entity.getTriggerType())
                .status(entity.getStatus())
                .deletedSuccess(entity.getDeletedSuccess())
                .deletedArchived(entity.getDeletedArchived())
                .keptFailed(entity.getKeptFailed())
                .candidateTotal(entity.getCandidateTotal())
                .truncated(entity.getTruncated())
                .startedAt(entity.getStartedAt())
                .finishedAt(entity.getFinishedAt())
                .durationMs(entity.getDurationMs())
                .errorMsg(entity.getErrorMsg())
                .build();
    }
}
