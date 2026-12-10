package com.enterprise.kb.common.observability;

import com.enterprise.kb.common.metrics.MetricsProperties;
import com.enterprise.kb.common.tracing.TracingProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【E-13】可观测标签规约唯一源的收敛校验。
 *
 * <p>本类的价值不在"测常量是不是这些值"，而在锁定<b>收敛没有偷偷放宽准入</b>：
 * 指标仍然拿不到 {@code http.path}、Span 仍然拿不到 {@code hit_type}，
 * 两份清单与 E-11 / E-12 交付时逐项一致。这条断言一旦失败，说明有人"顺手"把某个键
 * 加进了共享段，等于同时放宽了两侧的基数防线。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("E-13 可观测标签规约（指标 / 链路共享唯一源）")
class ObservabilityTagConstTest {

    @Test
    @DisplayName("TC-OT01 指标白名单 37 项，与 E-11 交付清单逐项一致（E-13 加 reason、P4-01 加 source、P4-04 加 action/job、P4-08 加 provider/model、P5-02 加 mode、P5-04 加 kb_id/operator、P5-05 加 version/success/exceed_limit、P6-03 加 to/level、P6-04 加 phase/kind/from/result、P6-07 加 destroy_source）")
    void metricWhitelistMatchesE11() {
        assertThat(ObservabilityTagConst.METRIC_TAG_WHITELIST).containsExactly(
                "profile", "outcome", "errorCode", "method", "component", "group", "dimension", "layer",
                "type", "key", "trigger_type", "hit_type", "protect_type", "op_type", "flush_reason",
                "scope", "status", "strategy", "route_mode", "field", "reason", "source", "action", "job",
                "provider", "model", "mode", "kb_id", "operator", "version", "success", "exceed_limit",
                "phase", "kind", "from", "result", "to", "level", "destroy_source");
    }

    @Test
    @DisplayName("TC-OT02 Span 白名单 18 项：E-12 的 12 项 + P6-09 D26 的 5 项 Milvus 追溯标签 + P6-11 的 error_raw_stack")
    void spanWhitelistMatchesE12() {
        assertThat(ObservabilityTagConst.SPAN_TAG_WHITELIST).containsExactly(
                "profile", "outcome", "errorCode", "method", "component", "group", "dimension", "layer",
                "http.method", "http.path", "http.status_code", "span.kind", "error_raw_stack",
                "kbId", "docId", "chunkId", "action", "reason");
        // D26：溢出链路的业务标识只能出现在 Span 侧，绝不能进指标白名单（无界基数）
        assertThat(ObservabilityTagConst.METRIC_TAG_WHITELIST).doesNotContain("kbId", "docId", "chunkId");
    }

    @Test
    @DisplayName("TC-OT03 两侧互不越界：指标无 http.path，Span 无 hit_type/flush_reason")
    void listsDoNotLeakAcrossSides() {
        assertThat(ObservabilityTagConst.METRIC_TAG_WHITELIST)
                .doesNotContain("http.path", "http.method", "http.status_code", "span.kind");
        assertThat(ObservabilityTagConst.SPAN_TAG_WHITELIST)
                .doesNotContain("hit_type", "protect_type", "flush_reason", "op_type", "route_mode", "strategy");
    }

    @Test
    @DisplayName("TC-OT04 merge 保持入参顺序且结果不可变")
    void mergeKeepsOrderAndIsImmutable() {
        List<String> merged = ObservabilityTagConst.merge(List.of("a", "b"), List.of("c"));
        assertThat(merged).containsExactly("a", "b", "c");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> merged.add("d"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    @DisplayName("TC-OT05 allowed：大小写不敏感、去空白、空清单/空键一律拒绝")
    void allowedRules() {
        List<String> whitelist = List.of("profile", "errorCode");
        assertThat(ObservabilityTagConst.allowed(whitelist, " ERRORCODE ")).isTrue();
        assertThat(ObservabilityTagConst.allowed(whitelist, "profile")).isTrue();
        assertThat(ObservabilityTagConst.allowed(whitelist, "userId")).isFalse();
        assertThat(ObservabilityTagConst.allowed(whitelist, "  ")).isFalse();
        assertThat(ObservabilityTagConst.allowed(whitelist, null)).isFalse();
        assertThat(ObservabilityTagConst.allowed(List.of(), "profile")).isFalse();
        assertThat(ObservabilityTagConst.allowed(null, "profile")).isFalse();
    }

    @Test
    @DisplayName("TC-OT06 highRisk：userId/ip/token/email 命中，errorCode/span.kind 不命中")
    void highRiskRules() {
        assertThat(ObservabilityTagConst.highRisk("userId")).isTrue();
        assertThat(ObservabilityTagConst.highRisk("client_ip")).isTrue();
        assertThat(ObservabilityTagConst.highRisk("access_token")).isTrue();
        assertThat(ObservabilityTagConst.highRisk("userEmail")).isTrue();
        assertThat(ObservabilityTagConst.highRisk("trace_id")).isTrue();
        assertThat(ObservabilityTagConst.highRisk("errorCode")).isFalse();
        assertThat(ObservabilityTagConst.highRisk("span.kind")).isFalse();
        assertThat(ObservabilityTagConst.highRisk(null)).isFalse();
    }

    @Test
    @DisplayName("TC-OT07 两个 Properties 的默认清单都指向唯一源（不是各自复制一份）")
    void propertiesDelegateToSingleSource() {
        assertThat(MetricsProperties.DEFAULT_TAG_WHITELIST)
                .isSameAs(ObservabilityTagConst.METRIC_TAG_WHITELIST);
        assertThat(TracingProperties.DEFAULT_TAG_WHITELIST)
                .isSameAs(ObservabilityTagConst.SPAN_TAG_WHITELIST);
        // 覆盖能力仍在：Properties 的 whitelisted/tagAllowed 仍按自身清单判定
        MetricsProperties metrics = new MetricsProperties();
        metrics.setTagWhitelist(List.of("profile"));
        assertThat(metrics.whitelisted("profile")).isTrue();
        assertThat(metrics.whitelisted("errorCode")).isFalse();
        TracingProperties tracing = new TracingProperties();
        tracing.setSpanTagWhitelist(List.of("http.path"));
        assertThat(tracing.tagAllowed("HTTP.PATH")).isTrue();
        assertThat(tracing.tagAllowed("outcome")).isFalse();
    }

    @Test
    @DisplayName("TC-OT08 脱敏占位值与长度上限两侧同源")
    void redactionConstantsShared() {
        assertThat(ObservabilityTagConst.REDACTED).isEqualTo("__redacted__");
        assertThat(ObservabilityTagConst.MAX_TAG_VALUE_LENGTH).isEqualTo(128);
        assertThat(com.enterprise.kb.common.metrics.MetricsRegistry.REDACTED)
                .isEqualTo(ObservabilityTagConst.REDACTED);
        assertThat(com.enterprise.kb.common.tracing.SpanHelper.REDACTED)
                .isEqualTo(ObservabilityTagConst.REDACTED);
        assertThat(com.enterprise.kb.common.tracing.SpanHelper.MAX_TAG_VALUE_LENGTH)
                .isEqualTo(ObservabilityTagConst.MAX_TAG_VALUE_LENGTH);
    }
}
