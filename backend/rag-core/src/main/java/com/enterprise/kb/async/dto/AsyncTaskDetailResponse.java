package com.enterprise.kb.async.dto;

import com.enterprise.kb.async.constant.AsyncTaskResourceType;
import com.enterprise.kb.async.constant.AsyncTaskType;
import com.enterprise.kb.async.entity.KbAsyncTask;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;

/**
 * 【P2-26】任务详情（含关联文档列表与失败明细）。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
public class AsyncTaskDetailResponse {

    /** 任务ID */
    private final String taskId;

    /** 任务类型码 */
    private final String taskType;

    /** 任务类型展示名 */
    private final String taskTypeName;

    /** 【P2-27】任务类型说明（详情页展示，帮助使用者理解这个任务在做什么） */
    private final String taskTypeDescription;

    /** 【P2-28】绑定资源类型：KB/DOC/VECTOR_DL；null=全局任务（仅管理员可见） */
    private final String resourceType;

    /** 【P2-28】绑定资源类型展示名 */
    private final String resourceTypeName;

    /** 【P2-28】绑定资源ID（kbId 或 docId） */
    private final Long resourceId;

    /** 关联知识库ID */
    private final Long kbId;

    /** 关联文档ID列表（JSON 数组形态；P2-29 起 doc_ids 也可能是上下文对象，此时该列表为空） */
    private final List<Long> docIds;

    /** 【P2-29】任务子类型（如向量死信批量的 RETRY/ARCHIVE/REMOVE；其他类型为空） */
    private final String subType;

    /** 【P2-29】任务子类型展示名（重试/归档/物理删除） */
    private final String subTypeName;

    /** 【P2-29】成功条数（= 已完成 - 失败，便于前端直接展示） */
    private final Integer successCount;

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

    /** 异常堆栈摘要（失败明细） */
    private final String errorSummary;

    /** 创建人 */
    private final String createBy;

    /** 创建时间 */
    private final LocalDateTime createTime;

    /** 结束时间 */
    private final LocalDateTime endTime;

    /** 过期清理时间 */
    private final LocalDateTime expireTime;

    /** 是否可取消（仅未结束任务） */
    private final boolean cancellable;

    /**
     * 由实体转换（解析 doc_ids JSON；解析失败不影响详情返回）。
     *
     * @param entity       任务实体
     * @param objectMapper JSON 工具
     * @param cancellable  是否可取消
     * @return 详情
     */
    public static AsyncTaskDetailResponse of(KbAsyncTask entity, ObjectMapper objectMapper, boolean cancellable) {
        List<Long> ids = Collections.emptyList();
        String subType = null;
        if (entity.getDocIds() != null && !entity.getDocIds().isBlank()) {
            String raw = entity.getDocIds().trim();
            if (raw.startsWith("{")) {
                // 【P2-29】上下文对象形态：{ "subType": "RETRY" }（复用 doc_ids 承载，无 DB 变更）
                try {
                    subType = objectMapper.readTree(raw).path("subType").asText(null);
                } catch (Exception ignored) {
                    subType = null;
                }
            } else {
                try {
                    ids = objectMapper.readValue(raw, new TypeReference<List<Long>>() {
                    });
                } catch (Exception ignored) {
                    ids = Collections.emptyList();
                }
            }
        }
        int processed = entity.getProcessedCount() == null ? 0 : entity.getProcessedCount();
        int failed = entity.getFailedCount() == null ? 0 : entity.getFailedCount();
        return AsyncTaskDetailResponse.builder()
                .taskId(entity.getTaskId())
                .taskType(entity.getTaskType())
                .taskTypeName(AsyncTaskType.displayName(entity.getTaskType()))
                .taskTypeDescription(AsyncTaskType.description(entity.getTaskType()))
                .resourceType(entity.getResourceType())
                .resourceTypeName(AsyncTaskResourceType.displayName(entity.getResourceType()))
                .resourceId(entity.getResourceId())
                .kbId(entity.getKbId())
                .docIds(ids)
                .subType(subType)
                .subTypeName(subTypeName(subType))
                .successCount(Math.max(0, processed - failed))
                .status(entity.getStatus())
                .totalCount(entity.getTotalCount())
                .processedCount(entity.getProcessedCount())
                .failedCount(entity.getFailedCount())
                .progressPercent(entity.getProgressPercent())
                .errorSummary(entity.getErrorSummary())
                .createBy(entity.getCreateBy())
                .createTime(entity.getCreateTime())
                .endTime(entity.getEndTime())
                .expireTime(entity.getExpireTime())
                .cancellable(cancellable)
                .build();
    }

    /**
     * 【P2-29】子类型展示名（与向量死信适配层的常量保持一致；其他类型为空串）。
     *
     * @param subType 子类型
     * @return 展示名
     */
    private static String subTypeName(String subType) {
        if (subType == null || subType.isBlank()) {
            return null;
        }
        return switch (subType) {
            case "RETRY" -> "重试";
            case "ARCHIVE" -> "归档";
            case "REMOVE" -> "物理删除";
            default -> subType;
        };
    }
}
