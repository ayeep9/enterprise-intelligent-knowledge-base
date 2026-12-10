package com.enterprise.kb.rag.history.archive;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P4-07】归档配置归一化与脱敏单测。
 *
 * <p>重点在"错配置不能炸"：archive-mode 写错一个字母、minio 参数只填一半，
 * 都必须退化成可用的本地归档，而不是让死信丢弃链路抛异常。</p>
 *
 * @author 企业智能知识库项目组
 */
class OutboxArchivePropertiesTest {

    private static OutboxArchiveProperties props(String mode) {
        OutboxArchiveProperties properties = new OutboxArchiveProperties();
        properties.setArchiveMode(mode);
        return properties;
    }

    @Test
    void defaultModeIsLocal() {
        OutboxArchiveProperties properties = new OutboxArchiveProperties();
        assertThat(properties.normalizedMode()).isEqualTo(OutboxArchiveProperties.MODE_LOCAL);
        assertThat(properties.minioRequested()).isFalse();
        assertThat(properties.minioConfigured()).isFalse();
        assertThat(properties.effectivePrefix()).isEqualTo(OutboxArchiveProperties.DEFAULT_OBJECT_PREFIX);
    }

    @Test
    void modeIsNormalizedAndIllegalFallsBackToLocal() {
        assertThat(props("  MINIO  ").normalizedMode()).isEqualTo(OutboxArchiveProperties.MODE_MINIO);
        assertThat(props("minio").minioRequested()).isTrue();
        // 拼错/空/其他值一律 local，不抛异常
        assertThat(props("minios").normalizedMode()).isEqualTo(OutboxArchiveProperties.MODE_LOCAL);
        assertThat(props("").normalizedMode()).isEqualTo(OutboxArchiveProperties.MODE_LOCAL);
        assertThat(props(null).normalizedMode()).isEqualTo(OutboxArchiveProperties.MODE_LOCAL);
    }

    @Test
    void minioConfiguredRequiresEndpointAndBucketOnly() {
        OutboxArchiveProperties properties = props("minio");
        OutboxArchiveProperties.Minio minio = new OutboxArchiveProperties.Minio();
        properties.setMinio(minio);

        assertThat(properties.minioConfigured()).isFalse();

        minio.setEndpoint("http://rag-dev-minio:9000");
        assertThat(properties.minioConfigured()).as("只有 endpoint 不够").isFalse();

        minio.setBucket("kb-dead-archive");
        assertThat(properties.minioConfigured()).isTrue();

        // key/secret 留空是合法的：由 MinioArchiveSender 回退 kb.storage 凭据
        assertThat(minio.getAccessKey()).isNull();
        assertThat(minio.getSecretKey()).isNull();
    }

    @Test
    void effectivePrefixTrimsTrailingSlashAndFallsBack() {
        OutboxArchiveProperties properties = props("minio");
        OutboxArchiveProperties.Minio minio = new OutboxArchiveProperties.Minio();
        properties.setMinio(minio);

        assertThat(properties.effectivePrefix()).isEqualTo("dead-letter-archive");

        minio.setPrefix("  archive/p407/  ");
        assertThat(properties.effectivePrefix()).isEqualTo("archive/p407");

        minio.setPrefix("   ");
        assertThat(properties.effectivePrefix()).isEqualTo("dead-letter-archive");
    }

    @Test
    void minioNullBlockDoesNotThrow() {
        OutboxArchiveProperties properties = props("minio");
        properties.setMinio(null);
        assertThat(properties.minioConfigured()).isFalse();
        assertThat(properties.effectivePrefix()).isEqualTo("dead-letter-archive");
        assertThat(properties.view()).containsEntry("minioConfigured", false);
    }

    @Test
    void viewMasksCredentials() {
        OutboxArchiveProperties properties = props("minio");
        OutboxArchiveProperties.Minio minio = new OutboxArchiveProperties.Minio();
        minio.setEndpoint("http://rag-dev-minio:9000");
        minio.setBucket("kb-dead-archive");
        minio.setAccessKey("minioadmin");
        minio.setSecretKey("minioadmin");
        properties.setMinio(minio);

        Map<String, Object> view = properties.view();

        assertThat(view).containsEntry("archiveMode", "minio")
                .containsEntry("normalizedMode", "minio")
                .containsEntry("minioConfigured", true)
                .containsEntry("minioBucket", "kb-dead-archive")
                .containsEntry("objectPrefix", "dead-letter-archive");
        // 首尾各留两位，中间打星；原文绝不能出现在 view 里
        assertThat(view.get("minioAccessKey")).isEqualTo("mi****in");
        assertThat(view.get("minioSecretKey")).isEqualTo("mi****in");
        assertThat(view.values()).doesNotContain("minioadmin");
    }

    @Test
    void shortCredentialIsFullyMasked() {
        OutboxArchiveProperties properties = props("minio");
        OutboxArchiveProperties.Minio minio = new OutboxArchiveProperties.Minio();
        minio.setAccessKey("ab");
        minio.setSecretKey("abcd");
        properties.setMinio(minio);

        Map<String, Object> view = properties.view();
        assertThat(view.get("minioAccessKey")).isEqualTo("****");
        assertThat(view.get("minioSecretKey")).isEqualTo("****");
    }
}
