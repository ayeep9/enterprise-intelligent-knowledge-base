package com.enterprise.kb.document.dto;

import com.enterprise.kb.document.entity.KbDocument;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;

/**
 * 文档解析状态响应。
 *
 * <p><b>关于 status 与 chunkCount 的语义</b>：{@code status} 描述的是
 * <b>最近一次解析尝试</b>的结果；{@code chunkCount} 描述的是<b>当前可用的切片数量</b>。
 * 两者可能不一致——例如文档曾解析成功（已有 10 个切片），
 * 之后重新解析失败，此时 status=FAILED 而 chunkCount 仍为 10
 * （旧切片依然可用于检索）。这是刻意设计，避免一次失败的重新解析
 * 把之前可用的检索结果一并销毁。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
@Schema(description = "文档解析状态")
public class ParseStatusResponse {

    /** 文档ID */
    private final Long documentId;

    /** 所属知识库ID */
    private final Long kbId;

    /** 文件名 */
    private final String fileName;

    /** 状态码：0=待解析，1=解析中，2=解析成功，3=解析失败 */
    private final Integer status;

    /** 状态描述 */
    private final String statusDesc;

    /** 当前可用切片数量 */
    private final Integer chunkCount;

    /** 失败原因（status=3 时有值） */
    private final String errorMsg;

    /** 状态最后更新时间 */
    private final LocalDateTime updateTime;

    /**
     * 由文档实体构建响应。
     *
     * @param document 文档实体
     * @return 解析状态响应
     */
    public static ParseStatusResponse of(KbDocument document) {
        return ParseStatusResponse.builder()
                .documentId(document.getId())
                .kbId(document.getKbId())
                .fileName(document.getFileName())
                .status(document.getStatus())
                .statusDesc(describe(document.getStatus()))
                .chunkCount(document.getChunkCount())
                .errorMsg(document.getErrorMsg())
                .updateTime(document.getUpdateTime())
                .build();
    }

    /**
     * 状态码转中文描述。
     *
     * @param status 状态码
     * @return 描述文本
     */
    private static String describe(Integer status) {
        if (status == null) {
            return "未知";
        }
        return switch (status) {
            case KbDocument.STATUS_PENDING -> "待解析";
            case KbDocument.STATUS_PARSING -> "解析中";
            case KbDocument.STATUS_SUCCESS -> "解析成功";
            case KbDocument.STATUS_FAILED -> "解析失败";
            case KbDocument.STATUS_DEAD -> "已达重试上限，请重置重试";
            default -> "未知";
        };
    }
}
