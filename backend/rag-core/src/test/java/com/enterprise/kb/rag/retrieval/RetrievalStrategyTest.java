package com.enterprise.kb.rag.retrieval;

import com.enterprise.kb.rag.hybrid.RetrievalMode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P4-01】请求级检索策略的解析契约。
 *
 * <p>策略是"优化项"而不是"安全边界"，因此解析必须<b>宽松且不抛异常</b>：前端传错值、
 * 老版本客户端不传值，都不能让检索失败，只能回落到 {@link RetrievalStrategy#AUTO}。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
class RetrievalStrategyTest {

    @Test
    @DisplayName("TC-RS01 大小写与空白都不影响解析")
    void parsesCaseInsensitively() {
        assertThat(RetrievalStrategy.parse(" mix ")).isEqualTo(RetrievalStrategy.MIX);
        assertThat(RetrievalStrategy.parse("Vector_Only")).isEqualTo(RetrievalStrategy.VECTOR_ONLY);
        assertThat(RetrievalStrategy.parse("bm25_only")).isEqualTo(RetrievalStrategy.BM25_ONLY);
    }

    @Test
    @DisplayName("TC-RS02 HYBRID 是历史叫法，映射到 MIX")
    void mapsLegacyHybridName() {
        assertThat(RetrievalStrategy.parse("HYBRID")).isEqualTo(RetrievalStrategy.MIX);
        assertThat(RetrievalStrategy.parse("hybrid")).isEqualTo(RetrievalStrategy.MIX);
    }

    @Test
    @DisplayName("TC-RS03 空值与非法值一律回落 AUTO（不抛异常）")
    void fallsBackToAuto() {
        assertThat(RetrievalStrategy.parse(null)).isEqualTo(RetrievalStrategy.AUTO);
        assertThat(RetrievalStrategy.parse("")).isEqualTo(RetrievalStrategy.AUTO);
        assertThat(RetrievalStrategy.parse("   ")).isEqualTo(RetrievalStrategy.AUTO);
        assertThat(RetrievalStrategy.parse("SQL_INJECT")).isEqualTo(RetrievalStrategy.AUTO);
        assertThat(RetrievalStrategy.parse("MIX;DROP")).isEqualTo(RetrievalStrategy.AUTO);
    }

    @Test
    @DisplayName("TC-RS04 AUTO 不覆盖全局模式（toMode 返回 null），显式策略才映射到 P3 模式")
    void mapsToHybridMode() {
        assertThat(RetrievalStrategy.AUTO.toMode()).isNull();
        assertThat(RetrievalStrategy.MIX.toMode()).isEqualTo(RetrievalMode.HYBRID);
        assertThat(RetrievalStrategy.VECTOR_ONLY.toMode()).isEqualTo(RetrievalMode.VECTOR_ONLY);
        assertThat(RetrievalStrategy.BM25_ONLY.toMode()).isEqualTo(RetrievalMode.BM25_ONLY);
    }

    @Test
    @DisplayName("TC-RS05 explicit() 只在非 AUTO 时为 true")
    void explicitOnlyForConcreteStrategies() {
        assertThat(RetrievalStrategy.AUTO.explicit()).isFalse();
        assertThat(RetrievalStrategy.MIX.explicit()).isTrue();
    }
}
