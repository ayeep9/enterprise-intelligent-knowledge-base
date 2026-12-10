package com.enterprise.kb.rag.trace;

import com.enterprise.kb.common.log.MaskService;
import com.enterprise.kb.common.log.StructLogProperties;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.metrics.RagSlowQuerySample;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P6-02/D10】RAG_TRACE 链路日志 queryText 脱敏单元测试。
 *
 * <p>缺陷现场：{@code RAG_TRACE} 是 INFO 级结构化日志，{@code queryText} 直接落盘。
 * 用户完全可能把手机号、邮箱写进问题里（"帮我查 13812345678 的订单"），
 * 于是明文 PII 进了日志文件与日志平台——这是最典型的"日志泄露"路径。</p>
 *
 * <p>修复口径：<b>复用</b> E-10 已有的 {@link MaskService}（同一套 {@code app.base.struct-log}
 * 规则），不另写一套正则；顺序是<b>先截断再脱敏</b>：截断可能切断号码，
 * 在截断后的文本上仍能命中完整片段，反之先脱敏再截断会露出残段。</p>
 *
 * <p>脱敏总开关关闭时（默认关闭）行为与修复前一致，属刻意的 fail-open：
 * 与结构化日志同一口径，避免"追踪日志脱敏了、业务日志没脱敏"的错觉。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("P6-02/D10 RAG_TRACE queryText 脱敏")
class RagSlowQueryTracerMaskingTest {

    private static final String PHONE = "13812345678";

    private RagSlowQueryProperties properties;

    private RagSlowThresholdStore thresholdStore;

    private RagRetrievalMetrics metrics;

    private MaskService maskService;

    private RagSlowQueryTracer tracer;

    @BeforeEach
    void setUp() {
        properties = new RagSlowQueryProperties();
        properties.setEnabled(true);
        properties.setLogEnabled(true);
        properties.setQueryMaxLength(200);

        thresholdStore = mock(RagSlowThresholdStore.class);
        when(thresholdStore.get(any())).thenReturn(OptionalLong.empty());
        metrics = mock(RagRetrievalMetrics.class);

        StructLogProperties structLogProperties = new StructLogProperties();
        structLogProperties.setEnabled(true);
        structLogProperties.setMaskEnabled(true);
        maskService = new MaskService(structLogProperties);

        tracer = new RagSlowQueryTracer(properties, thresholdStore, metrics, new ObjectMapper());
        ReflectionTestUtils.setField(tracer, "maskService", maskService);
    }

    @Test
    @DisplayName("TC-D10-01 手机号在链路上下文里被掩码")
    void phoneIsMasked() {
        RagTraceContext ctx = tracer.begin("帮我查 13812345678 的订单", List.of(1L), false, false);

        assertThat(ctx.getQueryText())
                .as("手机号必须只保留前 3 后 4，中间掩码")
                .isEqualTo("帮我查 138****5678 的订单");
        assertThat(ctx.getQueryText()).doesNotContain(PHONE);
    }

    @Test
    @DisplayName("TC-D10-02 邮箱在链路上下文里被掩码")
    void emailIsMasked() {
        RagTraceContext ctx = tracer.begin("把结果发到 zhangsan@example.com 谢谢", List.of(1L), false, false);

        assertThat(ctx.getQueryText())
                .doesNotContain("zhangsan@example.com")
                .contains("***@example.com");
    }

    @Test
    @DisplayName("TC-D10-03 慢查询采样与 JSON 日志里不出现明文 PII")
    void sampleAndJsonAreMasked() {
        RagTraceContext ctx = tracer.begin("联系 13812345678 或 lisi@corp.cn", List.of(1L), false, false);

        tracer.finish(ctx, 5_000L, "success");

        ArgumentCaptor<RagSlowQuerySample> captor = ArgumentCaptor.forClass(RagSlowQuerySample.class);
        verify(metrics).recordSlowQuery(captor.capture());
        RagSlowQuerySample sample = captor.getValue();

        assertThat(sample.queryText()).doesNotContain(PHONE).doesNotContain("lisi@corp.cn");
        assertThat(tracer.toJson(sample, 1_000L))
                .as("最终落盘的 JSON 才是泄露面，必须单独断言")
                .doesNotContain(PHONE)
                .doesNotContain("lisi@corp.cn");
    }

    @Test
    @DisplayName("TC-D10-04 截断仍在脱敏之前生效（超长查询不会整段落盘）")
    void truncationAppliesBeforeMasking() {
        properties.setQueryMaxLength(10);
        RagTraceContext ctx = tracer.begin("13812345678 后面还有很长的描述内容", List.of(1L), false, false);

        assertThat(ctx.getQueryText()).hasSizeLessThanOrEqualTo(10);
        assertThat(ctx.getQueryText()).doesNotContain(PHONE);
    }

    @Test
    @DisplayName("TC-D10-05 脱敏总开关关闭时保持原行为（fail-open，与结构化日志同口径）")
    void maskingDisabledKeepsLegacyBehavior() {
        StructLogProperties off = new StructLogProperties();
        off.setEnabled(true);
        off.setMaskEnabled(false);
        ReflectionTestUtils.setField(tracer, "maskService", new MaskService(off));

        RagTraceContext ctx = tracer.begin("帮我查 13812345678 的订单", List.of(1L), false, false);

        assertThat(ctx.getQueryText())
                .as("开关关闭时不应悄悄改变日志内容，否则与结构化日志口径不一致")
                .contains(PHONE);
    }

    @Test
    @DisplayName("TC-D10-06 未注入 MaskService 时降级为不脱敏，不抛异常")
    void missingMaskServiceFailsOpen() {
        ReflectionTestUtils.setField(tracer, "maskService", null);

        RagTraceContext ctx = tracer.begin("帮我查 13812345678 的订单", List.of(1L), false, false);

        assertThat(ctx.getQueryText()).contains(PHONE);
        tracer.finish(ctx, 10L, "success");
        verify(metrics).recordSlowQuery(any());
        verify(metrics, org.mockito.Mockito.atLeastOnce()).recordTraceLog(any());
    }

    @Test
    @DisplayName("TC-D10-07 空查询不触发任何脱敏分支")
    void nullQueryStaysNull() {
        assertThat(tracer.truncateQuery(null)).isNull();
        assertThat(tracer.truncateQuery("")).isEmpty();
    }

    /**
     * 兜底断言：确认未被使用的桩方法不会引发 NPE（记录一次阈值解析）。
     */
    @Test
    @DisplayName("TC-D10-08 阈值解析走全局默认（无单库覆盖）")
    void thresholdFallsBackToGlobal() {
        when(thresholdStore.get(anyLong())).thenReturn(OptionalLong.empty());
        assertThat(tracer.resolveThreshold(9L)).isEqualTo(properties.getThresholdMs());
    }
}
