package com.enterprise.kb.audit.dto;

import com.enterprise.kb.audit.entity.SysOperationAuditLog;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;

/**
 * 【P2-14】审计日志响应（列表与详情共用；详情含完整快照）。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
public class AuditLogResponse {

    /** 日志ID */
    private final Long id;

    /** 操作人ID */
    private final Long operatorId;

    /** 操作人名称 */
    private final String operatorName;

    /** 操作时间 */
    private final LocalDateTime operateTime;

    /** 操作IP */
    private final String operateIp;

    /** 请求 UA */
    private final String userAgent;

    /** 模块 */
    private final String module;

    /** 操作类型 */
    private final String action;

    /** 业务对象ID */
    private final Long targetId;

    /** 业务对象名称 */
    private final String targetName;

    /** 【P2-20】所属知识库ID（历史记录可能为 null） */
    private final Long kbId;

    /** 【P2-20】所属文档ID（历史记录可能为 null） */
    private final Long docId;

    /** 操作前快照 */
    private final String beforeSnapshot;

    /** 操作后快照 */
    private final String afterSnapshot;

    /** 操作结果：SUCCESS / FAIL */
    private final String result;

    /** 错误信息 */
    private final String errorMsg;

    /** 耗时（毫秒） */
    private final Long durationMs;

    /**
     * 由实体构建响应。
     *
     * @param entity 审计日志实体
     * @return 响应对象
     */
    public static AuditLogResponse of(SysOperationAuditLog entity) {
        return AuditLogResponse.builder()
                .id(entity.getId())
                .operatorId(entity.getOperatorId())
                .operatorName(entity.getOperatorName())
                .operateTime(entity.getOperateTime())
                .operateIp(entity.getOperateIp())
                .userAgent(entity.getUserAgent())
                .module(entity.getModule())
                .action(entity.getAction())
                .targetId(entity.getTargetId())
                .targetName(entity.getTargetName())
                .kbId(entity.getKbId())
                .docId(entity.getDocId())
                .beforeSnapshot(entity.getBeforeSnapshot())
                .afterSnapshot(entity.getAfterSnapshot())
                .result(entity.getResult())
                .errorMsg(entity.getErrorMsg())
                .durationMs(entity.getDurationMs())
                .build();
    }
}
