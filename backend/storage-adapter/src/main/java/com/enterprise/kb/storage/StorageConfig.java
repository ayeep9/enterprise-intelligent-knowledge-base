package com.enterprise.kb.storage;

import io.minio.MinioAsyncClient;
import io.minio.MinioClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 【P2-30】对象存储装配：按 {@code kb.storage.type} 自动注入对应的 {@link ObjectStorageClient} 实现。
 *
 * <p><b>配置驱动、零代码切换</b>：</p>
 * <ul>
 *     <li>{@code minio}（默认，兼容存量）→ {@link MinioStorageClient}；</li>
 *     <li>{@code seaweed} → {@link SeaweedFsStorageClient}（架构预留空实现）；</li>
 *     <li>{@code oss} → {@link OssStorageClient}（架构预留空实现）。</li>
 * </ul>
 *
 * <p>业务代码注入的仍是 {@code FileStorage}（{@link ObjectStorageClient} 继承自它），
 * 因此切换存储类型时业务层一行不用改。</p>
 *
 * <p><b>关于 MinIO 的两个客户端</b>：minio-java 8.5.x 的同步 {@link MinioClient} 未暴露分片上传 API，
 * 该能力只在 {@code S3Base}（{@link MinioAsyncClient}）上，因此保留两个客户端，
 * 由 {@link MinioStorageClient} 内部同步等待，对外仍是阻塞式接口。</p>
 *
 * <p><b>刻意不在启动时探测存储可用性</b>：只校验配置完整性；桶创建交由
 * {@link ObjectStorageClient#ensureBucket()} 在首次上传时惰性完成（与历史行为一致）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Configuration
public class StorageConfig {

    /** 【P2-30】统一存储配置（启动时回填旧键并校验完整性） */
    private final StorageProperties properties;

    /** 【P2-30】旧键 kb.minio.*（兼容回填用，可缺省） */
    private final StorageProperties.LegacyMinio legacy;

    /**
     * 构造注入统一配置与旧键配置。
     *
     * @param properties 统一存储配置（{@code kb.storage.*}）
     * @param legacy     旧键配置（{@code kb.minio.*}）
     */
    public StorageConfig(StorageProperties properties, StorageProperties.LegacyMinio legacy) {
        this.properties = properties;
        this.legacy = legacy;
    }

    /**
     * 启动期准备：把旧键 {@code kb.minio.*} 回填到统一配置，并校验配置完整性。
     *
     * <p>回填只作用于"未显式配置"的项，因此新键优先、旧键兜底，存量环境零改动；
     * 校验失败会快速失败并明确指出该改哪个键（与历史 MinIO 装配的行为一致）。</p>
     *
     * @param properties 统一存储配置
     * @param legacy     旧键配置（{@code kb.minio.*}）
     */
    @jakarta.annotation.PostConstruct
    public void init() {
        properties.applyLegacyFallback(legacy);
        log.info("对象存储配置就绪 | type={} | endpoint={} | bucket={}",
                properties.getType(), properties.getEndpoint(), properties.getBucket());
        if (!properties.isComplete()) {
            throw new IllegalStateException(
                    "对象存储配置不完整，缺失：" + properties.missingHint()
                            + "；请在 application-local.yml 配置 kb.storage.endpoint / access-key / secret-key"
                            + "（旧键 kb.minio.* 仍然兼容）");
        }
    }

    /**
     * MinIO 同步客户端（仅 type=minio 时创建）。
     *
     * @param properties 统一存储配置（已回填旧键）
     * @return MinioClient
     */
    @Bean
    @ConditionalOnProperty(name = "kb.storage.type", havingValue = "minio", matchIfMissing = true)
    public MinioClient minioClient(StorageProperties properties) {
        log.info("初始化 MinIO 同步客户端 | endpoint={} | bucket={}",
                properties.getEndpoint(), properties.getBucket());
        return MinioClient.builder()
                .endpoint(properties.getEndpoint())
                .credentials(properties.getAccessKey(), properties.getSecretKey())
                .build();
    }

    /**
     * MinIO 异步客户端（仅分片上传用；仅 type=minio 时创建）。
     *
     * @param properties 统一存储配置
     * @return MinioAsyncClient
     */
    @Bean
    @ConditionalOnProperty(name = "kb.storage.type", havingValue = "minio", matchIfMissing = true)
    public MinioAsyncClient minioAsyncClient(StorageProperties properties) {
        log.info("初始化 MinIO 异步客户端（分片上传用） | endpoint={}", properties.getEndpoint());
        return MinioAsyncClient.builder()
                .endpoint(properties.getEndpoint())
                .credentials(properties.getAccessKey(), properties.getSecretKey())
                .build();
    }

    /**
     * MinIO 存储实现（默认）。
     *
     * @param minioClient      同步客户端
     * @param minioAsyncClient 异步客户端
     * @param properties       统一存储配置
     * @return 对象存储客户端
     */
    @Bean
    @ConditionalOnProperty(name = "kb.storage.type", havingValue = "minio", matchIfMissing = true)
    public ObjectStorageClient minioStorageClient(MinioClient minioClient,
                                                  MinioAsyncClient minioAsyncClient,
                                                  StorageProperties properties) {
        return new MinioStorageClient(minioClient, minioAsyncClient, properties);
    }

    /**
     * SeaweedFS 存储实现（架构预留）。
     *
     * @param properties 统一存储配置
     * @return 对象存储客户端
     */
    @Bean
    @ConditionalOnProperty(name = "kb.storage.type", havingValue = "seaweed")
    public ObjectStorageClient seaweedFsStorageClient(StorageProperties properties) {
        return new SeaweedFsStorageClient(properties);
    }

    /**
     * OSS/COS 存储实现（架构预留）。
     *
     * @param properties 统一存储配置
     * @return 对象存储客户端
     */
    @Bean
    @ConditionalOnProperty(name = "kb.storage.type", havingValue = "oss")
    public ObjectStorageClient ossStorageClient(StorageProperties properties) {
        return new OssStorageClient(properties);
    }
}
