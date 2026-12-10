package com.enterprise.kb.storage;

import com.enterprise.kb.common.storage.StorageException;
import com.enterprise.kb.common.storage.StoredObjectInfo;
import com.enterprise.kb.common.storage.UploadPartInfo;
import com.google.common.collect.ArrayListMultimap;
import com.google.common.collect.Multimap;
import io.minio.BucketExistsArgs;
import io.minio.GetObjectArgs;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.ListObjectsArgs;
import io.minio.ListPartsResponse;
import io.minio.MakeBucketArgs;
import io.minio.MinioAsyncClient;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.Result;
import io.minio.RemoveObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.StatObjectResponse;
import io.minio.UploadPartResponse;
import io.minio.errors.ErrorResponseException;
import io.minio.http.Method;
import io.minio.messages.Part;
import lombok.extern.slf4j.Slf4j;

import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 基于 MinIO 的对象存储实现。
 *
 * <p>本类是 MinIO SDK 的唯一接触点——所有受检异常都在此收敛为
 * {@link StorageException}，业务层无需感知存储细节。</p>
 *
 * <p><b>关于分片上传为何走异步客户端</b>：minio-java 8.5.x 的同步 {@link MinioClient}
 * 未暴露 multipart API，这部分能力只在 {@code S3Base}（即 {@link MinioAsyncClient}）上。
 * 因此这里用异步客户端发起调用，再用 {@link #await} 在本适配层内同步等待结果，
 * 对外仍然是阻塞式接口，业务代码与事务语义都不受影响。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
public class MinioStorageClient implements ObjectStorageClient {

    /** 单次 listParts 最大返回条数；本项目单文件分片数远小于该值（500MB / 5MB = 100） */
    private static final int LIST_PARTS_MAX = 1000;

    /** 同步客户端：常规对象操作 */
    private final MinioClient minioClient;

    /** 异步客户端：分片上传操作 */
    private final MinioAsyncClient minioAsyncClient;

    private final StorageProperties properties;

    /** 存储桶就绪标记，避免每次上传都发一次 HEAD 请求 */
    private final AtomicBoolean bucketReady = new AtomicBoolean(false);

    public MinioStorageClient(MinioClient minioClient, MinioAsyncClient minioAsyncClient,
                            StorageProperties properties) {
        this.minioClient = minioClient;
        this.minioAsyncClient = minioAsyncClient;
        this.properties = properties;
    }

    // ==================================================================
    // 桶与常规对象操作（同步客户端）
    // ==================================================================

    @Override
    public List<String> listObjectKeys(String prefix) {
        List<String> keys = new java.util.ArrayList<>();
        try {
            ListObjectsArgs.Builder builder = ListObjectsArgs.builder()
                    .bucket(properties.getBucket()).recursive(true);
            if (prefix != null && !prefix.isBlank()) {
                builder.prefix(prefix);
            }
            for (Result<io.minio.messages.Item> result : minioClient.listObjects(builder.build())) {
                keys.add(result.get().objectName());
            }
            return keys;
        } catch (Exception ex) {
            throw new StorageException("MinIO 对象列举失败 | bucket=" + properties.getBucket(), ex);
        }
    }

    @Override
    public boolean bucketExists() {
        try {
            return minioClient.bucketExists(BucketExistsArgs.builder().bucket(properties.getBucket()).build());
        } catch (Exception ex) {
            throw new StorageException("MinIO 桶存在性检查失败 | bucket=" + properties.getBucket(), ex);
        }
    }

    @Override
    public String describe() {
        return "minio(endpoint=" + properties.getEndpoint() + ", bucket=" + properties.getBucket() + ")";
    }

    @Override
    public void ensureBucket() {
        if (bucketReady.get()) {
            return;
        }
        synchronized (bucketReady) {
            if (bucketReady.get()) {
                return;
            }
            try {
                String bucket = properties.getBucket();
                boolean exists = minioClient.bucketExists(BucketExistsArgs.builder().bucket(bucket).build());
                if (!exists) {
                    minioClient.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
                    log.info("已创建 MinIO 存储桶 | bucket={}", bucket);
                }
                bucketReady.set(true);
            } catch (Exception ex) {
                // 适配层统一收敛异常；bucketReady 保持 false，下次调用会重试
                throw new StorageException("检查/创建存储桶失败：" + properties.getBucket(), ex);
            }
        }
    }

    @Override
    public void putObject(String objectKey, InputStream inputStream, long size, String contentType) {
        ensureBucket();
        try (InputStream in = inputStream) {
            minioClient.putObject(PutObjectArgs.builder()
                    .bucket(properties.getBucket())
                    .object(objectKey)
                    .stream(in, size, -1)
                    .contentType(contentType)
                    .build());
            log.debug("直传完成 | objectKey={} | size={}", objectKey, size);
        } catch (Exception ex) {
            throw new StorageException("上传对象失败：" + objectKey, ex);
        }
    }

    @Override
    public boolean objectExists(String objectKey) {
        try {
            minioClient.statObject(StatObjectArgs.builder()
                    .bucket(properties.getBucket())
                    .object(objectKey)
                    .build());
            return true;
        } catch (ErrorResponseException ex) {
            // NoSuchKey 属于"正常的不存在"，不应视为故障
            if ("NoSuchKey".equals(ex.errorResponse().code())) {
                return false;
            }
            throw new StorageException("查询对象失败：" + objectKey, ex);
        } catch (Exception ex) {
            throw new StorageException("查询对象失败：" + objectKey, ex);
        }
    }

    @Override
    public StoredObjectInfo statObject(String objectKey) {
        try {
            StatObjectResponse stat = minioClient.statObject(StatObjectArgs.builder()
                    .bucket(properties.getBucket())
                    .object(objectKey)
                    .build());
            return new StoredObjectInfo(objectKey, stat.size(), stat.contentType(), stat.etag());
        } catch (Exception ex) {
            throw new StorageException("查询对象元信息失败：" + objectKey, ex);
        }
    }

    @Override
    public void removeObject(String objectKey) {
        try {
            minioClient.removeObject(RemoveObjectArgs.builder()
                    .bucket(properties.getBucket())
                    .object(objectKey)
                    .build());
            log.debug("已删除对象 | objectKey={}", objectKey);
        } catch (Exception ex) {
            throw new StorageException("删除对象失败：" + objectKey, ex);
        }
    }

    @Override
    public String presignedGetUrl(String objectKey, int expireSeconds, String downloadName) {
        try {
            GetPresignedObjectUrlArgs.Builder builder = GetPresignedObjectUrlArgs.builder()
                    .method(Method.GET)
                    .bucket(properties.getBucket())
                    .object(objectKey)
                    .expiry(expireSeconds);
            if (downloadName != null && !downloadName.isBlank()) {
                Map<String, String> extra = new HashMap<>(1);
                extra.put("response-content-disposition", buildContentDisposition(downloadName));
                builder.extraQueryParams(extra);
            }
            return minioClient.getPresignedObjectUrl(builder.build());
        } catch (Exception ex) {
            throw new StorageException("生成下载地址失败：" + objectKey, ex);
        }
    }

    @Override
    public InputStream getObject(String objectKey) {
        try {
            return minioClient.getObject(GetObjectArgs.builder()
                    .bucket(properties.getBucket())
                    .object(objectKey)
                    .build());
        } catch (Exception ex) {
            throw new StorageException("读取对象失败：" + objectKey, ex);
        }
    }

    // ==================================================================
    // 分片上传（异步客户端 + 适配层内同步等待）
    // ==================================================================

    @Override
    public String initMultipartUpload(String objectKey, String contentType) {
        ensureBucket();
        Multimap<String, String> headers = ArrayListMultimap.create();
        if (contentType != null && !contentType.isBlank()) {
            headers.put("Content-Type", contentType);
        }
        try {
            // region 传 null 由 SDK 自动探测；extraQueryParams 无需要则传 null
            String uploadId = await(minioAsyncClient.createMultipartUploadAsync(
                    properties.getBucket(), null, objectKey, headers, null)).result().uploadId();
            log.debug("初始化分片上传 | objectKey={} | uploadId={}", objectKey, uploadId);
            return uploadId;
        } catch (StorageException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new StorageException("初始化分片上传失败：" + objectKey, ex);
        }
    }

    @Override
    public String uploadPart(String objectKey, String uploadId, int partNumber,
                             InputStream inputStream, long size) {
        try (InputStream in = inputStream) {
            UploadPartResponse response = await(minioAsyncClient.uploadPartAsync(
                    properties.getBucket(), null, objectKey, in, size, uploadId, partNumber, null, null));
            log.debug("分片上传完成 | objectKey={} | partNumber={} | size={}", objectKey, partNumber, size);
            return response.etag();
        } catch (StorageException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new StorageException(
                    "上传分片失败：objectKey=" + objectKey + ", partNumber=" + partNumber, ex);
        }
    }

    @Override
    public List<UploadPartInfo> listParts(String objectKey, String uploadId) {
        try {
            ListPartsResponse response = await(minioAsyncClient.listPartsAsync(
                    properties.getBucket(), null, objectKey, LIST_PARTS_MAX, null, uploadId, null, null));
            return response.result().partList().stream()
                    .map(part -> new UploadPartInfo(part.partNumber(), part.etag(), part.partSize()))
                    .sorted(Comparator.comparingInt(UploadPartInfo::partNumber))
                    .toList();
        } catch (StorageException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new StorageException("查询已上传分片失败：objectKey=" + objectKey
                    + ", uploadId=" + uploadId, ex);
        }
    }

    @Override
    public void completeMultipartUpload(String objectKey, String uploadId) {
        try {
            // 先 listParts 拿到 SDK 的 Part 列表再合并：
            // 既省去业务层维护 ETag 列表，也避免手工构造 Part 时字段不全导致合并失败
            ListPartsResponse listed = await(minioAsyncClient.listPartsAsync(
                    properties.getBucket(), null, objectKey, LIST_PARTS_MAX, null, uploadId, null, null));
            List<Part> parts = listed.result().partList();
            if (parts.isEmpty()) {
                throw new StorageException("没有已上传的分片，无法合并：" + objectKey);
            }
            await(minioAsyncClient.completeMultipartUploadAsync(
                    properties.getBucket(), null, objectKey, uploadId, parts.toArray(new Part[0]), null, null));
            log.info("分片合并完成 | objectKey={} | parts={}", objectKey, parts.size());
        } catch (StorageException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new StorageException("合并分片失败：" + objectKey, ex);
        }
    }

    @Override
    public void abortMultipartUpload(String objectKey, String uploadId) {
        try {
            await(minioAsyncClient.abortMultipartUploadAsync(
                    properties.getBucket(), null, objectKey, uploadId, null, null));
            log.info("已中止分片上传 | objectKey={} | uploadId={}", objectKey, uploadId);
        } catch (Exception ex) {
            // 中止失败不应阻断业务：分片会随 MinIO 的过期清理策略回收
            log.warn("中止分片上传失败（忽略） | objectKey={} | uploadId={} | reason={}",
                    objectKey, uploadId, ex.getMessage());
        }
    }

    // ==================================================================
    // 内部工具
    // ==================================================================

    /**
     * 等待异步调用完成。
     *
     * <p>把 {@code CompletableFuture} 的受检异常展开为原始异常再包装，
     * 避免异常链里多一层无信息量的 {@code ExecutionException}。</p>
     *
     * @param future 异步结果
     * @param <T>    结果类型
     * @return 同步结果
     */
    private <T> T await(CompletableFuture<T> future) {
        try {
            return future.get();
        } catch (InterruptedException ex) {
            // 恢复中断标志，避免吞掉中断信号
            Thread.currentThread().interrupt();
            throw new StorageException("对象存储操作被中断", ex);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() == null ? ex : ex.getCause();
            throw new StorageException("对象存储操作失败：" + cause.getMessage(), cause);
        }
    }

    /**
     * 构造 Content-Disposition，兼容中文文件名。
     *
     * <p>按 RFC 5987 同时给出 ASCII 回退名与 UTF-8 编码名，
     * 否则中文文件名在部分浏览器会乱码或被截断。</p>
     *
     * @param downloadName 原始文件名
     * @return Content-Disposition 值
     */
    private String buildContentDisposition(String downloadName) {
        String asciiFallback = downloadName.replaceAll("[^\\x20-\\x7E]", "_").replace("\"", "'");
        String encoded = URLEncoder.encode(downloadName, StandardCharsets.UTF_8).replace("+", "%20");
        return "attachment; filename=\"" + asciiFallback + "\"; filename*=UTF-8''" + encoded;
    }
}
