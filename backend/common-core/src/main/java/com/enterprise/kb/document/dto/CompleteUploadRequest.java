package com.enterprise.kb.document.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import lombok.Getter;
import lombok.Setter;

/**
 * 完成分片上传请求。
 *
 * <p>只需 uploadId：分片的 ETag 列表由服务端通过 listParts 获取，
 * 避免客户端漏传或错传 ETag 导致合并失败。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Schema(description = "完成分片上传请求")
public class CompleteUploadRequest {

    /** 分片上传ID */
    @Schema(description = "分片上传ID")
    @NotBlank(message = "上传ID不能为空")
    private String uploadId;
}
