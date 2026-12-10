package com.enterprise.kb.parse.dto;

import com.enterprise.kb.parse.entity.KbDocumentParseTask;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;

/**
 * 【P2-16】解析任务列表/详情响应。
 *
 * <p>字段与任务表一一对应，额外补上"文档名称/知识库名称"两个展示字段：
 * 后台运维看到一排雪花ID无法判断是哪个文档出的问题，名称必须在服务端补齐
 * （前端逐个查文档会产生 N+1 请求）。</p>
 *
 * <p>{@code errorMsg + errorStack} 一并返回：详情弹窗要用 {@code <pre>} 展示完整失败现场，
 * 列表侧只展示 {@code statusDesc} 与 {@code errorMsg} 摘要。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
public class ParseTaskResponse {

    /** 任务ID */
    private final Long id;

    /** 文档ID */
    private final Long docId;

    /** 文档名称（文档已删除时为空） */
    private final String docName;

    /** 知识库ID */
    private final Long kbId;

    /** 知识库名称（知识库已删除时为空） */
    private final String kbName;

    /** 任务状态：0排队 1运行 2成功 3可重试失败 4超时 5死信 */
    private final Integer taskStatus;

    /** 状态描述（便于前端直接展示与排障） */
    private final String statusDesc;

    /** 当前已重试次数 */
    private final Integer retryCount;

    /** 最大重试次数 */
    private final Integer maxRetry;

    /** 下次调度执行时间 */
    private final LocalDateTime nextExecuteTime;

    /** 最近一次失败原因（摘要） */
    private final String errorMsg;

    /** 最近一次失败堆栈（完整现场） */
    private final String errorStack;

    /** 本次执行开始时间 */
    private final LocalDateTime startedAt;

    /** 本次执行结束时间 */
    private final LocalDateTime finishedAt;

    /** 本次执行耗时（毫秒） */
    private final Long durationMs;

    /** 创建时间 */
    private final LocalDateTime createTime;

    /** 更新时间 */
    private final LocalDateTime updateTime;

    /**
     * 实体转响应。
     *
     * @param entity  任务实体
     * @param docName 文档名称（可空）
     * @param kbName  知识库名称（可空）
     * @return 响应对象
     */
    public static ParseTaskResponse of(KbDocumentParseTask entity, String docName, String kbName) {
        return ParseTaskResponse.builder()
                .id(entity.getId())
                .docId(entity.getDocId())
                .docName(docName)
                .kbId(entity.getKbId())
                .kbName(kbName)
                .taskStatus(entity.getTaskStatus())
                .statusDesc(describeStatus(entity.getTaskStatus()))
                .retryCount(entity.getRetryCount())
                .maxRetry(entity.getMaxRetry())
                .nextExecuteTime(entity.getNextExecuteTime())
                .errorMsg(entity.getErrorMsg())
                .errorStack(entity.getErrorStack())
                .startedAt(entity.getStartedAt())
                .finishedAt(entity.getFinishedAt())
                .durationMs(entity.getDurationMs())
                .createTime(entity.getCreateTime())
                .updateTime(entity.getUpdateTime())
                .build();
    }

    /**
     * 状态描述。
     *
     * @param status 状态值
     * @return 描述文本
     */
    public static String describeStatus(Integer status) {
        if (status == null) {
            return "未知";
        }
        return switch (status) {
            case KbDocumentParseTask.STATUS_QUEUED -> "排队中";
            case KbDocumentParseTask.STATUS_RUNNING -> "解析中";
            case KbDocumentParseTask.STATUS_SUCCESS -> "解析成功";
            case KbDocumentParseTask.STATUS_FAILED_RETRY -> "待重试";
            case KbDocumentParseTask.STATUS_TIMEOUT -> "执行超时";
            case KbDocumentParseTask.STATUS_DEAD -> "已死信";
            default -> "未知";
        };
    }
}
