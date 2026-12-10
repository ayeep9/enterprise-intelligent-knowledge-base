package com.enterprise.kb.storage;

import com.enterprise.kb.common.storage.StorageException;
import lombok.extern.slf4j.Slf4j;

import java.io.InputStream;
import java.util.List;

/**
 * 【P2-30】SeaweedFS（S3 网关）存储实现——<b>架构预留的空实现</b>。
 *
 * <p>SeaweedFS 提供兼容 S3 的网关（{@code weed s3}），因此补齐方式很直接：
 * 复用与 {@link MinioStorageClient} 相同的 S3 调用，仅替换 SDK 或端点配置即可。
 * 本次交付只做架构预埋（按需求"预留空实现"），**未接入真实调用**——
 * 所有方法都会抛出 {@link StorageException} 并给出明确指引，避免"配置写错却静默写入错误位置"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
public class SeaweedFsStorageClient implements ObjectStorageClient {

    /** 未实现提示 */
    private static final String NOT_IMPLEMENTED =
            "SeaweedFS 存储实现尚未接入（P2-30 架构预留）。"
                    + "补齐方式：在 SeaweedFsStorageClient 中接入 SeaweedFS S3 网关（weed s3）后重新编译，"
                    + "并把 kb.storage.endpoint 指向网关地址；或先切回 kb.storage.type=minio。";

    public SeaweedFsStorageClient(StorageProperties properties) {
        log.warn("【P2-30】已选择 SeaweedFS 存储类型，但该实现为架构预留空实现 | endpoint={} | bucket={}",
                properties.getEndpoint(), properties.getBucket());
    }

    @Override
    public void ensureBucket() {
        throw new StorageException(NOT_IMPLEMENTED);
    }

    @Override
    public void putObject(String objectKey, InputStream inputStream, long size, String contentType) {
        throw new StorageException(NOT_IMPLEMENTED);
    }

    @Override
    public boolean objectExists(String objectKey) {
        throw new StorageException(NOT_IMPLEMENTED);
    }

    @Override
    public com.enterprise.kb.common.storage.StoredObjectInfo statObject(String objectKey) {
        throw new StorageException(NOT_IMPLEMENTED);
    }

    @Override
    public InputStream getObject(String objectKey) {
        throw new StorageException(NOT_IMPLEMENTED);
    }

    @Override
    public void removeObject(String objectKey) {
        throw new StorageException(NOT_IMPLEMENTED);
    }

    @Override
    public String presignedGetUrl(String objectKey, int expireSeconds, String downloadName) {
        throw new StorageException(NOT_IMPLEMENTED);
    }

    @Override
    public String initMultipartUpload(String objectKey, String contentType) {
        throw new StorageException(NOT_IMPLEMENTED);
    }

    @Override
    public String uploadPart(String objectKey, String uploadId, int partNumber, InputStream inputStream, long size) {
        throw new StorageException(NOT_IMPLEMENTED);
    }

    @Override
    public List<com.enterprise.kb.common.storage.UploadPartInfo> listParts(String objectKey, String uploadId) {
        throw new StorageException(NOT_IMPLEMENTED);
    }

    @Override
    public void completeMultipartUpload(String objectKey, String uploadId) {
        throw new StorageException(NOT_IMPLEMENTED);
    }

    @Override
    public void abortMultipartUpload(String objectKey, String uploadId) {
        throw new StorageException(NOT_IMPLEMENTED);
    }

    @Override
    public List<String> listObjectKeys(String prefix) {
        throw new StorageException(NOT_IMPLEMENTED);
    }

    @Override
    public boolean bucketExists() {
        throw new StorageException(NOT_IMPLEMENTED);
    }

    @Override
    public String describe() {
        return "seaweed(未实现)";
    }
}
