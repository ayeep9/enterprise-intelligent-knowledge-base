package com.enterprise.kb.storage;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P2-30】统一存储配置单元测试。
 *
 * <p>覆盖：旧键 kb.minio.* 回填规则（只填空白项）、配置完整性校验与缺失提示、类型判断。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P2-30：统一存储配置")
@org.junit.jupiter.api.Tag("unit")
class StoragePropertiesTest {

    @Test
    @DisplayName("TC-P1：旧键只回填未显式配置的项（新键优先）")
    void shouldFallbackOnlyForBlankFields() {
        StorageProperties properties = new StorageProperties();
        properties.setEndpoint("http://new:9000");
        properties.setBucket("kb-new");

        StorageProperties.LegacyMinio legacy = new StorageProperties.LegacyMinio();
        legacy.setEndpoint("http://legacy:9000");
        legacy.setAccessKey("legacy-ak");
        legacy.setSecretKey("legacy-sk");
        legacy.setBucket("kb-legacy");

        properties.applyLegacyFallback(legacy);

        assertThat(properties.getEndpoint()).as("新键优先").isEqualTo("http://new:9000");
        assertThat(properties.getBucket()).as("新键优先").isEqualTo("kb-new");
        assertThat(properties.getAccessKey()).as("未配置则回填").isEqualTo("legacy-ak");
        assertThat(properties.getSecretKey()).isEqualTo("legacy-sk");
        assertThat(properties.isComplete()).isTrue();
    }

    @Test
    @DisplayName("TC-P2：配置不完整时给出明确缺失项；类型判断大小写不敏感")
    void shouldReportMissingFields() {
        StorageProperties properties = new StorageProperties();
        assertThat(properties.isComplete()).isFalse();
        assertThat(properties.missingHint()).contains("kb.storage.endpoint")
                .contains("kb.storage.access-key").contains("kb.storage.secret-key");

        properties.setEndpoint("http://127.0.0.1:9000");
        properties.setAccessKey("ak");
        properties.setSecretKey("sk");
        assertThat(properties.isComplete()).isTrue();
        assertThat(properties.missingHint()).isEmpty();
        assertThat(properties.isMinio()).isTrue();
        properties.setType("MINIO");
        assertThat(properties.isMinio()).isTrue();
        properties.setType("oss");
        assertThat(properties.isMinio()).isFalse();
        assertThat(properties.getPresignExpireSeconds()).isEqualTo(3600);
    }
}
