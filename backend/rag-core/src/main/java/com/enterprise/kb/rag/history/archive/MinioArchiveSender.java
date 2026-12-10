package com.enterprise.kb.rag.history.archive;

import com.enterprise.kb.rag.entity.KbRagHistoryOutbox;
import com.enterprise.kb.storage.StorageProperties;
import io.minio.BucketExistsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 【P4-07】MinIO 归档实现：把死信 CSV 传到对象存储，避免"容器卷一删、备份全丢"。
 *
 * <p><b>凭据来源有两套，优先级明确</b>：</p>
 * <ol>
 *     <li>{@code app.rag.outbox.minio.endpoint/access-key/secret-key} 齐全 → 建一个<b>专用</b>
 *         {@link MinioClient}（归档桶可能和文档桶不在同一个实例/账号）；</li>
 *     <li>否则复用 Spring 里已有的 {@code MinioClient} Bean（由 {@code kb.storage.*} 装配），
 *         桶名回退 {@code kb.storage.bucket}——绝大多数环境就是同一套账号。</li>
 * </ol>
 *
 * <p><b>对象名带日期分区</b>（{@code dead-letter-archive/2026/11/19/outbox-dead-backup_*.csv}）：
 * 运维按天翻，也方便将来给桶配生命周期规则自动转冷/过期。</p>
 *
 * <p>本类<b>不</b>在启动时探测连通性：MinIO 未启动不应该影响应用启动，
 * 归档失败只会在真正丢弃死信那一刻以指标 + 日志的形式暴露。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class MinioArchiveSender implements DeadLetterArchiveSender {

    /** 对象名里的日期分区格式。 */
    private static final DateTimeFormatter DATE_PARTITION = DateTimeFormatter.ofPattern("yyyy/MM/dd");

    private final OutboxArchiveProperties properties;

    /** 复用存储模块的客户端；{@code kb.storage.type} 非 minio 时该 Bean 不存在。 */
    @Autowired(required = false)
    private MinioClient sharedClient;

    /** 桶名/凭据回退来源；同样允许缺失（单测手工 new 时不注入）。 */
    @Autowired(required = false)
    private StorageProperties storageProperties;

    /** 专用客户端（懒创建，只在配置了独立 endpoint 时使用）。 */
    private volatile MinioClient dedicatedClient;

    /**
     * 构造注入归档配置。
     *
     * @param properties 归档配置
     */
    public MinioArchiveSender(OutboxArchiveProperties properties) {
        this.properties = properties;
    }

    /**
     * 模式名。
     *
     * @return {@code minio}
     */
    @Override
    public String mode() {
        return OutboxArchiveProperties.MODE_MINIO;
    }

    /**
     * 上传 CSV 到归档桶。
     *
     * @param csv  CSV 文件
     * @param rows 死信记录（仅用于日志计数）
     * @return 归档结果（含对象名）
     */
    @Override
    public ArchiveResult archive(Path csv, List<KbRagHistoryOutbox> rows) {
        if (csv == null || !Files.isRegularFile(csv)) {
            throw new IllegalStateException("待归档的 CSV 不存在：" + csv);
        }
        MinioClient client = client();
        if (client == null) {
            // 抛出去让 service 统一降级到 local：缺客户端不是"数据丢了"，只是"没上传"
            throw new IllegalStateException("MinIO 客户端不可用（kb.storage.type 非 minio 且未配置 app.rag.outbox.minio）");
        }
        String bucket = bucket();
        if (bucket == null) {
            throw new IllegalStateException("未配置归档桶（app.rag.outbox.minio.bucket 与 kb.storage.bucket 均为空）");
        }
        String objectName = properties.effectivePrefix() + "/"
                + LocalDate.now().format(DATE_PARTITION) + "/" + csv.getFileName();
        try {
            ensureBucket(client, bucket);
            long size = Files.size(csv);
            try (var in = Files.newInputStream(csv, StandardOpenOption.READ)) {
                client.putObject(PutObjectArgs.builder()
                        .bucket(bucket)
                        .object(objectName)
                        .stream(in, size, -1)
                        .contentType("text/csv; charset=utf-8")
                        .build());
            }
            log.info("【P4-07 OUTBOX-ARCHIVE】已上传 MinIO | 桶={} | 对象={} | 记录数={} | 大小={}B",
                    bucket, objectName, rows == null ? 0 : rows.size(), size);
            return ArchiveResult.ok("minio://" + bucket + "/" + objectName);
        } catch (Exception ex) {
            throw new IllegalStateException("MinIO 上传失败：" + ex.getMessage(), ex);
        }
    }

    /**
     * 取可用客户端：优先专用配置，其次共享 Bean。
     *
     * @return 客户端，可能为 null
     */
    private MinioClient client() {
        OutboxArchiveProperties.Minio cfg = properties.getMinio();
        if (cfg != null && notBlank(cfg.getEndpoint())) {
            if (dedicatedClient == null) {
                synchronized (this) {
                    if (dedicatedClient == null) {
                        // 归档桶与文档桶不同实例时才走到这里；凭据缺省回退共享配置
                        String access = notBlank(cfg.getAccessKey()) ? cfg.getAccessKey()
                                : (storageProperties == null ? null : storageProperties.getAccessKey());
                        String secret = notBlank(cfg.getSecretKey()) ? cfg.getSecretKey()
                                : (storageProperties == null ? null : storageProperties.getSecretKey());
                        dedicatedClient = MinioClient.builder()
                                .endpoint(cfg.getEndpoint())
                                .credentials(access, secret)
                                .build();
                        log.info("【P4-07 OUTBOX-ARCHIVE】使用专用 MinIO 客户端 | endpoint={}", cfg.getEndpoint());
                    }
                }
            }
            return dedicatedClient;
        }
        return sharedClient;
    }

    /**
     * 取生效桶名：归档配置优先，其次回退存储配置。
     *
     * @return 桶名，均未配置时返回 null
     */
    private String bucket() {
        OutboxArchiveProperties.Minio cfg = properties.getMinio();
        if (cfg != null && notBlank(cfg.getBucket())) {
            return cfg.getBucket().trim();
        }
        if (storageProperties != null && notBlank(storageProperties.getBucket())) {
            return storageProperties.getBucket().trim();
        }
        return null;
    }

    /**
     * 桶不存在则创建（幂等）。
     *
     * <p>为什么不依赖 {@code ObjectStorageClient.ensureBucket()}：那是文档存储的惰性逻辑，
     * 归档桶可能压根没被文档链路碰过，这里自己保证最稳妥。</p>
     *
     * @param client 客户端
     * @param bucket 桶名
     * @throws Exception 探测/创建失败
     */
    private void ensureBucket(MinioClient client, String bucket) throws Exception {
        boolean exists = client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build());
        if (!exists) {
            client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
            log.info("【P4-07 OUTBOX-ARCHIVE】归档桶不存在，已创建 | 桶={}", bucket);
        }
    }

    private static boolean notBlank(String value) {
        return value != null && !value.trim().isEmpty();
    }
}
