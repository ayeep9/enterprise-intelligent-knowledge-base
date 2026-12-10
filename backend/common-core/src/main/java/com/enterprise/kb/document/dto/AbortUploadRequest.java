package com.enterprise.kb.document.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import lombok.Getter;
import lombok.Setter;

/**
 * 中止分片上传请求。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Schema(description = "中止分片上传请求")
public class AbortUploadRequest {

    /** 分片上传ID */
    @Schema(description = "分片上传ID")
    @NotBlank(message = "上传ID不能为空")
    private String uploadId;
}
