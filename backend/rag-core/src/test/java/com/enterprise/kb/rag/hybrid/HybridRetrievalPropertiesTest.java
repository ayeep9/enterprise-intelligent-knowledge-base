package com.enterprise.kb.rag.hybrid;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-16】混合检索配置单元测试：模式有效值推导与参数兜底。
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-16：混合检索配置")
@org.junit.jupiter.api.Tag("unit")
class HybridRetrievalPropertiesTest {

    @Test
    @DisplayName("开关关闭时无论配什么模式都按纯向量执行（存量兼容）")
    void shouldFallbackToVectorWhenDisabled() {
        HybridRetrievalProperties properties = new HybridRetrievalProperties();
        properties.setEnabled(false);
        properties.setMode(RetrievalMode.HYBRID);

        assertThat(properties.effectiveMode()).isEqualTo(RetrievalMode.VECTOR_ONLY);
        assertThat(properties.parallelHybrid()).isFalse();
    }

    @Test
    @DisplayName("混合模式下两路都关闭退化为纯向量")
    void shouldFallbackToVectorWhenBothPathsOff() {
        HybridRetrievalProperties properties = new HybridRetrievalProperties();
        properties.setEnabled(true);
        properties.setMode(RetrievalMode.HYBRID);
        properties.setVectorEnabled(false);
        properties.setBm25Enabled(false);

        assertThat(properties.effectiveMode()).isEqualTo(RetrievalMode.VECTOR_ONLY);
    }

    @Test
    @DisplayName("混合模式缺一路时退化为剩下的那一路")
    void shouldDegradeToRemainingPathInHybrid() {
        HybridRetrievalProperties withoutVector = new HybridRetrievalProperties();
        withoutVector.setEnabled(true);
        withoutVector.setMode(RetrievalMode.HYBRID);
        withoutVector.setVectorEnabled(false);
        assertThat(withoutVector.effectiveMode()).isEqualTo(RetrievalMode.BM25_ONLY);

        HybridRetrievalProperties withoutBm25 = new HybridRetrievalProperties();
        withoutBm25.setEnabled(true);
        withoutBm25.setMode(RetrievalMode.HYBRID);
        withoutBm25.setBm25Enabled(false);
        assertThat(withoutBm25.effectiveMode()).isEqualTo(RetrievalMode.VECTOR_ONLY);
    }

    @Test
    @DisplayName("纯 BM25 模式但关键词路被关闭时退化为纯向量")
    void shouldFallbackToVectorWhenBm25Disabled() {
        HybridRetrievalProperties properties = new HybridRetrievalProperties();
        properties.setEnabled(true);
        properties.setMode(RetrievalMode.BM25_ONLY);
        properties.setBm25Enabled(false);

        assertThat(properties.effectiveMode()).isEqualTo(RetrievalMode.VECTOR_ONLY);
    }

    @Test
    @DisplayName("纯 BM25 与混合模式在开启时生效")
    void shouldKeepModeWhenEnabled() {
        HybridRetrievalProperties properties = new HybridRetrievalProperties();
        properties.setEnabled(true);
        properties.setMode(RetrievalMode.BM25_ONLY);
        assertThat(properties.effectiveMode()).isEqualTo(RetrievalMode.BM25_ONLY);

        properties.setMode(RetrievalMode.HYBRID);
        assertThat(properties.effectiveMode()).isEqualTo(RetrievalMode.HYBRID);
        assertThat(properties.parallelHybrid()).isTrue();
    }

    @Test
    @DisplayName("非法数值配置被兜底为默认值，不影响检索")
    void shouldSanitizeIllegalNumbers() {
        HybridRetrievalProperties properties = new HybridRetrievalProperties();
        properties.setVectorWeight(0D);
        properties.setBm25Weight(-1D);
        properties.setRrfK(0);
        properties.setTimeoutMs(0L);

        assertThat(properties.safeVectorWeight()).isEqualTo(1.0D);
        assertThat(properties.safeBm25Weight()).isEqualTo(1.0D);
        assertThat(properties.safeRrfK()).isEqualTo(1);
        assertThat(properties.safeTimeoutMs()).isEqualTo(800L);
    }

    @Test
    @DisplayName("模式编码解析：未知与空值一律回到纯向量")
    void shouldResolveModeFromCode() {
        assertThat(RetrievalMode.fromCode("hybrid")).isEqualTo(RetrievalMode.HYBRID);
        assertThat(RetrievalMode.fromCode("BM25_ONLY")).isEqualTo(RetrievalMode.BM25_ONLY);
        assertThat(RetrievalMode.fromCode("vector_only")).isEqualTo(RetrievalMode.VECTOR_ONLY);
        assertThat(RetrievalMode.fromCode(null)).isEqualTo(RetrievalMode.VECTOR_ONLY);
        assertThat(RetrievalMode.fromCode("unknown")).isEqualTo(RetrievalMode.VECTOR_ONLY);
    }
}
