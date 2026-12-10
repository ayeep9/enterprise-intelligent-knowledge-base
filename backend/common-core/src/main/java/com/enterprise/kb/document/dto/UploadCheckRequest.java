package com.enterprise.kb.document.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

/**
 * 上传前检查请求：用于秒传判定与断点续传定位。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Schema(description = "上传前检查请求")
public class UploadCheckRequest {

    /** 目标知识库ID */
    @Schema(description = "目标知识库ID", example = "1")
    @NotNull(message = "知识库ID不能为空")
    private Long kbId;

    /** 原始文件名 */
    @Schema(description = "原始文件名", example = "员工手册.pdf")
    @NotBlank(message = "文件名不能为空")
    @Size(max = 255, message = "文件名长度不能超过 255")
    private String fileName;

    /** 文件总大小 */
    @Schema(description = "文件总大小（字节）", example = "10485760")
    @NotNull(message = "文件大小不能为空")
    @Min(value = 1, message = "文件大小必须大于 0")
    private Long fileSize;

    /** 文件内容 MD5（32 位十六进制） */
    @Schema(description = "文件内容 MD5（32位小写十六进制）", example = "d41d8cd98f00b204e9800998ecf8427e")
    @NotBlank(message = "文件 MD5 不能为空")
    @Pattern(regexp = "^[a-fA-F0-9]{32}$", message = "文件 MD5 必须是 32 位十六进制字符串")
    private String fileMd5;

    /** 期望的分片大小，为空则使用服务端默认值 */
    @Schema(description = "分片大小（字节），为空使用服务端默认值", example = "5242880")
    @Min(value = 1, message = "分片大小必须大于 0")
    private Integer chunkSize;

    /**
     * 【P6-02/D11】是否覆盖同 MD5 的存活文档。
     *
     * <p>为空按 {@code false} 处理（普通上传，命中秒传直接返回已存在文档）。
     * 置 {@code true} 时跳过秒传，上传完成后把旧文档移入回收站再落新文档，
     * 从而不必先删再传。</p>
     */
    @Schema(description = "是否覆盖同 MD5 的存活文档：false=命中秒传直接返回（默认），true=覆盖上传",
            example = "false")
    private Boolean overwrite;
}
