package com.enterprise.kb.storage;

import io.minio.MinioAsyncClient;
import io.minio.MinioClient;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P2-30】存储 Bean 动态注入测试（配置驱动切换）。
 *
 * <p>用 {@link ApplicationContextRunner} 精准验证"改一行配置换实现"：</p>
 * <ul>
 *     <li>不配 type → 默认 minio（兼容存量），并装配 MinIO 同步/异步客户端；</li>
 *     <li>{@code type=seaweed} / {@code type=oss} → 装配对应预留实现（且调用时给出明确未实现提示）；</li>
 *     <li>配置不完整 → 启动快速失败并指出缺哪个键。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P2-30：存储装配与配置驱动切换")
@org.junit.jupiter.api.Tag("unit")
class StorageConfigTest {

    /** 最小上下文：只加载存储装配与配置类 */
    @Configuration
    @EnableConfigurationProperties({StorageProperties.class, StorageProperties.LegacyMinio.class})
    @Import(StorageConfig.class)
    static class StorageOnlyConfig {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of())
            .withUserConfiguration(StorageOnlyConfig.class)
            .withPropertyValues(
                    "kb.storage.endpoint=http://127.0.0.1:9000",
                    "kb.storage.access-key=minioadmin",
                    "kb.storage.secret-key=minioadmin",
                    "kb.storage.bucket=kb-documents-test");

    @Test
    @DisplayName("TC-S1：默认（不配 type）→ MinIO 实现 + 同步/异步客户端就绪")
    void shouldDefaultToMinio() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(ObjectStorageClient.class);
            assertThat(context.getBean(ObjectStorageClient.class)).isInstanceOf(MinioStorageClient.class);
            assertThat(context).hasSingleBean(MinioClient.class);
            assertThat(context).hasSingleBean(MinioAsyncClient.class);
            assertThat(context.getBean(ObjectStorageClient.class).describe()).contains("minio");
        });
    }

    @Test
    @DisplayName("TC-S2：type=seaweed / oss → 装配对应预留实现，调用时抛出明确的未实现提示")
    void shouldSwitchImplementationByType() {
        runner.withPropertyValues("kb.storage.type=seaweed").run(context -> {
            ObjectStorageClient client = context.getBean(ObjectStorageClient.class);
            assertThat(client).isInstanceOf(SeaweedFsStorageClient.class);
            assertThat(client.describe()).contains("seaweed");
            // 未实现的存储不应静默写坏数据：任何操作都要明确报错
            assertThatThrownByUpload(client);
            assertThat(context).doesNotHaveBean(MinioClient.class);
        });
        runner.withPropertyValues("kb.storage.type=oss").run(context -> {
            ObjectStorageClient client = context.getBean(ObjectStorageClient.class);
            assertThat(client).isInstanceOf(OssStorageClient.class);
            assertThatThrownByUpload(client);
        });
    }

    @Test
    @DisplayName("TC-S3：配置不完整 → 启动失败且提示具体缺失项（杜绝静默无存储）")
    void shouldFailFastWhenConfigIncomplete() {
        new ApplicationContextRunner()
                .withUserConfiguration(StorageOnlyConfig.class)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasStackTraceContaining("对象存储配置不完整");
                });
    }

    @Test
    @DisplayName("TC-S4：旧键 kb.minio.* 自动回填（存量环境零改动）")
    void shouldFallbackToLegacyKeys() {
        new ApplicationContextRunner()
                .withUserConfiguration(StorageOnlyConfig.class)
                .withPropertyValues(
                        "kb.minio.endpoint=http://127.0.0.1:9000",
                        "kb.minio.access-key=legacy",
                        "kb.minio.secret-key=legacy",
                        "kb.minio.bucket=kb-legacy-bucket")
                .run(context -> {
                    StorageProperties properties = context.getBean(StorageProperties.class);
                    assertThat(properties.getEndpoint()).isEqualTo("http://127.0.0.1:9000");
                    assertThat(properties.getAccessKey()).isEqualTo("legacy");
                    assertThat(properties.getSecretKey()).isEqualTo("legacy");
                    assertThat(properties.getBucket()).isEqualTo("kb-legacy-bucket");
                    assertThat(context.getBean(ObjectStorageClient.class)).isInstanceOf(MinioStorageClient.class);
                });
    }

    /**
     * 断言未实现实现类在调用时抛出 StorageException（而不是静默成功）。
     *
     * @param client 存储客户端
     */
    private void assertThatThrownByUpload(ObjectStorageClient client) {
        try {
            client.upload("any", new java.io.ByteArrayInputStream(new byte[0]), 0, "text/plain");
            throw new AssertionError("未实现的存储实现不应静默成功");
        } catch (com.enterprise.kb.common.storage.StorageException ex) {
            assertThat(ex.getMessage()).contains("尚未接入");
        }
    }
}
