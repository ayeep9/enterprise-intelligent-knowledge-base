package com.enterprise.kb.common.storage;

/**
 * 对象元信息。
 *
 * @param objectKey   对象键
 * @param size        字节数
 * @param contentType MIME 类型
 * @param etag        ETag
 * @author 企业智能知识库项目组
 */
public record StoredObjectInfo(String objectKey, long size, String contentType, String etag) {
}
