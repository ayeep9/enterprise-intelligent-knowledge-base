package com.enterprise.kb.common.storage;

/**
 * 已上传分片信息。
 *
 * @param partNumber 分片序号，从 1 开始
 * @param etag       分片 ETag
 * @param size       分片字节数
 * @author 企业智能知识库项目组
 */
public record UploadPartInfo(int partNumber, String etag, long size) {
}
