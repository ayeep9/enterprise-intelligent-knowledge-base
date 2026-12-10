package com.enterprise.kb.document.dto;

import com.enterprise.kb.document.entity.KbDocument;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;

/**
 * 文档响应。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
@Schema(description = "文档信息")
public class DocumentResponse {

    /** 文档ID */
    private final Long id;

    /** 所属知识库ID */
    private final Long kbId;

    /** 文件名 */
    private final String fileName;

    /** 扩展名 */
    private final String fileExt;

    /** MIME 类型 */
    private final String contentType;

    /** 文件大小（字节） */
    private final Long fileSize;

    /** 文件 MD5 */
    private final String fileMd5;

    /** 解析状态码 */
    private final Integer status;

    /** 解析状态描述 */
    private final String statusDesc;

    /** 切片数量 */
    private final Integer chunkCount;

    /** 解析失败原因 */
    private final String errorMsg;

    /** 上传人ID */
    private final Long uploaderId;

    /** 上传时间 */
    private final LocalDateTime createTime;

    /**
     * 构建响应对象。
     *
     * @param document 文档实体
     * @return 文档响应
     */
    public static DocumentResponse of(KbDocument document) {
        return DocumentResponse.builder()
                .id(document.getId())
                .kbId(document.getKbId())
                .fileName(document.getFileName())
                .fileExt(document.getFileExt())
                .contentType(document.getContentType())
                .fileSize(document.getFileSize())
                .fileMd5(document.getFileMd5())
                .status(document.getStatus())
                .statusDesc(describeStatus(document.getStatus()))
                .chunkCount(document.getChunkCount())
                .errorMsg(document.getErrorMsg())
                .uploaderId(document.getUploaderId())
                .createTime(document.getCreateTime())
                .build();
    }

    /**
     * 状态码转中文描述。
     *
     * @param status 状态码
     * @return 描述文本
     */
    private static String describeStatus(Integer status) {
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
