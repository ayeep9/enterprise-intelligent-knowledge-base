package com.enterprise.kb.rag.export;

import io.minio.BucketExistsArgs;
import io.minio.GetObjectArgs;
import io.minio.ListObjectsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.Result;
import io.minio.messages.Item;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 【P3-15】临时导出文件存储（独立桶，<b>与文档桶物理隔离</b>）。
 *
 * <p><b>为什么不复用 {@code ObjectStorageClient}</b>：那个抽象是"单桶绑定"的
 * （桶名来自 {@code kb.storage.bucket}），而本功能要求导出文件落在
 * {@code kb.rag.export.bucket} 指定的另一个桶里——两套数据混在一个桶里，
 * 既不好做生命周期清理，也让"误删文档桶"这类事故的影响面变大。
 * 这里直接注入 Spring 已创建的 {@link MinioClient}（端点/凭据与文档存储同一套），
 * 只换桶名，不重复造连接配置。</p>
 *
 * <p><b>不向前端暴露任何地址</b>：本类只提供"按对象键收发字节"，预签名 URL 一律不生成；
 * 下载统一走 {@code /api/rag/query-export/{exportId}/download}。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class RagExportStorage {

    private final MinioClient minioClient;

    private final RagQueryExportProperties properties;

    private final AtomicBoolean bucketReady = new AtomicBoolean(false);

    public RagExportStorage(MinioClient minioClient, RagQueryExportProperties properties) {
        this.minioClient = minioClient;
        this.properties = properties;
    }

    /**
     * 惰性建桶（导出桶与文档桶分开创建，互不影响）。
     */
    public void ensureBucket() {
        if (bucketReady.get()) {
            return;
        }
        synchronized (bucketReady) {
            if (bucketReady.get()) {
                return;
            }
            String bucket = properties.getBucket();
            try {
                boolean exists = minioClient.bucketExists(BucketExistsArgs.builder().bucket(bucket).build());
                if (!exists) {
                    minioClient.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
                    log.info("【P3-15】已创建导出专用存储桶 | bucket={}", bucket);
                }
                bucketReady.set(true);
            } catch (Exception ex) {
                throw new IllegalStateException("检查/创建导出存储桶失败：" + bucket, ex);
            }
        }
    }

    /**
     * 上传导出文件。
     *
     * @param objectKey   对象键
     * @param content     内容字节
     * @param contentType MIME 类型
     */
    public void upload(String objectKey, byte[] content, String contentType) {
        ensureBucket();
        try (InputStream in = new ByteArrayInputStream(content)) {
            minioClient.putObject(PutObjectArgs.builder()
                    .bucket(properties.getBucket())
                    .object(objectKey)
                    .stream(in, content.length, -1)
                    .contentType(contentType)
                    .build());
        } catch (Exception ex) {
            throw new IllegalStateException("导出文件上传失败：" + objectKey, ex);
        }
    }

    /**
     * 下载导出文件（全量读入内存——导出上限 1000 行，单文件体量可控）。
     *
     * @param objectKey 对象键
     * @return 内容字节
     */
    public byte[] download(String objectKey) {
        try (InputStream in = minioClient.getObject(GetObjectArgs.builder()
                .bucket(properties.getBucket())
                .object(objectKey)
                .build())) {
            return in.readAllBytes();
        } catch (Exception ex) {
            throw new IllegalStateException("导出文件下载失败：" + objectKey, ex);
        }
    }

    /**
     * 删除对象（清理任务用；对象不存在也视为成功）。
     *
     * @param objectKey 对象键
     */
    public void delete(String objectKey) {
        try {
            minioClient.removeObject(RemoveObjectArgs.builder()
                    .bucket(properties.getBucket())
                    .object(objectKey)
                    .build());
        } catch (Exception ex) {
            throw new IllegalStateException("导出文件删除失败：" + objectKey, ex);
        }
    }

    /**
     * 列出"最后修改时间早于阈值"的对象（最多 {@code batch} 个）。
     *
     * @param threshold 时间阈值
     * @param batch     单次最多返回数
     * @return 过期对象键
     */
    public List<String> listExpired(Instant threshold, int batch) {
        List<String> keys = new ArrayList<>();
        if (threshold == null || batch <= 0) {
            return keys;
        }
        try {
            ListObjectsArgs.Builder builder = ListObjectsArgs.builder()
                    .bucket(properties.getBucket())
                    .recursive(true);
            for (Result<Item> result : minioClient.listObjects(builder.build())) {
                Item item = result.get();
                if (item.lastModified() != null && item.lastModified().toInstant().isBefore(threshold)) {
                    keys.add(item.objectName());
                    if (keys.size() >= batch) {
                        break;
                    }
                }
            }
            return keys;
        } catch (Exception ex) {
            throw new IllegalStateException("导出文件过期列举失败", ex);
        }
    }

    /**
     * 当前导出桶名（健康检查/日志展示；不返回给前端）。
     *
     * @return 桶名
     */
    public String bucket() {
        return properties.getBucket();
    }
}