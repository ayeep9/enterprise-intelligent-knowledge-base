package com.enterprise.kb.document.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

/**
 * 分片上传响应。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
@Schema(description = "分片上传响应")
public class PartUploadResponse {

    /** 分片序号 */
    private final int partNumber;

    /** 分片 ETag */
    private final String etag;

    /** 分片字节数 */
    private final long size;
}
