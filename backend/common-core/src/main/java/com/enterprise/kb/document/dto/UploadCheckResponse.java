package com.enterprise.kb.document.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

import java.util.List;

/**
 * 上传前检查响应。
 *
 * <p>三种结果由字段组合表达：</p>
 * <ul>
 *     <li><b>秒传</b>：{@code instantUpload = true}，{@code documentId} 为已存在的文档ID，前端直接结束</li>
 *     <li><b>断点续传</b>：{@code instantUpload = false}，{@code uploadedParts} 非空，
 *         前端只补传缺失分片</li>
 *     <li><b>全新上传</b>：{@code instantUpload = false}，{@code uploadedParts} 为空</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
@Schema(description = "上传前检查响应")
public class UploadCheckResponse {

    /** 是否命中秒传（知识库内已存在相同 MD5 的文件） */
    private final boolean instantUpload;

    /** 秒传命中时的文档ID */
    private final Long documentId;

    /** 分片上传ID，秒传时为空 */
    private final String uploadId;

    /** 对象键，秒传时为空 */
    private final String objectKey;

    /** 已成功上传的分片序号，用于断点续传 */
    private final List<Integer> uploadedParts;

    /** 分片大小（字节） */
    private final int chunkSize;

    /** 分片总数 */
    private final int totalChunks;

    /** 提示信息，便于前端直接展示 */
    private final String message;
}
