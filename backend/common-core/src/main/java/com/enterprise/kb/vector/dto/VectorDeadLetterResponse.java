package com.enterprise.kb.vector.dto;

import com.enterprise.kb.vector.entity.VectorDeleteDeadLetter;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;

/**
 * 【P2-03】归档死信列表/详情响应。
 *
 * <p>字段与 {@code kb_vector_delete_dl} 一一对应，不做额外加工：
 * 运维排查需要看到原始失败现场（chunk_ids 与 error_msg）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
public class VectorDeadLetterResponse {

    /** 死信ID */
    private final Long id;

    /** 文档ID */
    private final Long docId;

    /** 知识库ID */
    private final Long kbId;

    /** 切片ID列表（逗号分隔） */
    private final String chunkIds;

    /** 已重试次数 */
    private final Integer retryCount;

    /** 最大重试次数 */
    private final Integer maxRetry;

    /** 状态：0=待重试，1=已成功，2=已归档 */
    private final Integer status;

    /** 状态描述（便于前端直接展示与排障） */
    private final String statusDesc;

    /** 最近一次失败原因 */
    private final String errorMsg;

    /** 下次可重试时间 */
    private final LocalDateTime nextRetryTime;

    /** 创建时间 */
    private final LocalDateTime createTime;

    /** 更新时间 */
    private final LocalDateTime updateTime;

    /**
     * 实体转响应。
     *
     * @param entity 死信实体
     * @return 响应对象
     */
    public static VectorDeadLetterResponse of(VectorDeleteDeadLetter entity) {
        return VectorDeadLetterResponse.builder()
                .id(entity.getId())
                .docId(entity.getDocId())
                .kbId(entity.getKbId())
                .chunkIds(entity.getChunkIds())
                .retryCount(entity.getRetryCount())
                .maxRetry(entity.getMaxRetry())
                .status(entity.getStatus())
                .statusDesc(describeStatus(entity.getStatus()))
                .errorMsg(entity.getErrorMsg())
                .nextRetryTime(entity.getNextRetryTime())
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
    private static String describeStatus(Integer status) {
        if (status == null) {
            return "未知";
        }
        return switch (status) {
            case VectorDeleteDeadLetter.STATUS_PENDING -> "待重试";
            case VectorDeleteDeadLetter.STATUS_SUCCESS -> "已成功";
            case VectorDeleteDeadLetter.STATUS_ARCHIVED -> "已归档";
            default -> "未知";
        };
    }
}
