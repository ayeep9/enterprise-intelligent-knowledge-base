package com.enterprise.kb.monitor.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * 【P5-03】脚本指标接收端点的单元测试。
 *
 * <p>它只是一个"写指标"的窄口子，因此测试点集中在<b>白名单</b>上：
 * 指标名只能是清理脚本那一个，mode/outcome 只能是固定取值，非法值归一成默认而不是报错
 * （脚本是旁路，不能因为拼错一个词就让清理失败）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("P5-03 脚本指标接收端点")
class ScriptMetricControllerTest {

    private RagRetrievalMetrics metrics;

    private ScriptMetricController controller;

    @BeforeEach
    void setUp() {
        metrics = mock(RagRetrievalMetrics.class);
        controller = new ScriptMetricController();
        ReflectionTestUtils.setField(controller, "metrics", metrics);
    }

    @Test
    @DisplayName("TC-SM01 合法上报：接受并写入 {mode,outcome}")
    void acceptsValidMetric() {
        Result<Map<String, Object>> result = controller.report(Map.of(
                "metric", "app.rag.cache.legacy_purge_script",
                "mode", "execute",
                "outcome", "fail",
                "host", "ops-01"));

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getData()).containsEntry("mode", "execute").containsEntry("outcome", "fail");
        verify(metrics).recordCacheLegacyPurgeScript("execute", "fail", "unknown");
    }

    @Test
    @DisplayName("TC-SM02 指标名缺省即默认清理脚本指标（脚本可以只传 mode/outcome）")
    void defaultsMetricName() {
        Result<Map<String, Object>> result = controller.report(Map.of("mode", "dryrun"));

        assertThat(result.isSuccess()).isTrue();
        verify(metrics).recordCacheLegacyPurgeScript("dryrun", "success", "unknown");
    }

    @Test
    @DisplayName("TC-SM03 非白名单指标名被拒（不能拿这个端点写任意指标）")
    void rejectsUnknownMetric() {
        Result<Map<String, Object>> result = controller.report(Map.of("metric", "app.rag.retrieval"));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getCode()).isEqualTo(400);
        assertThat(result.getMessage()).contains("不支持的指标名");
        verifyNoInteractions(metrics);
    }

    @Test
    @DisplayName("TC-SM04 非法 mode/outcome 归一为默认值，不报错")
    void normalizesIllegalTags() {
        Result<Map<String, Object>> result = controller.report(Map.of(
                "mode", "DROP TABLE",
                "outcome", "maybe"));

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getData()).containsEntry("mode", "dryrun").containsEntry("outcome", "success");
        verify(metrics).recordCacheLegacyPurgeScript("dryrun", "success", "unknown");
    }

    @Test
    @DisplayName("TC-SM05 指标注册表未装配 → 明确失败，不抛 NPE")
    void failsWhenMetricsMissing() {
        ReflectionTestUtils.setField(controller, "metrics", null);

        Result<Map<String, Object>> result = controller.report(Map.of("mode", "dryrun"));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getMessage()).contains("未装配");
    }

    @Test
    @DisplayName("TC-SM06 写入异常被收敛成失败响应（不让异常冒到全局处理器）")
    void swallowsWriteFailure() {
        org.mockito.Mockito.doThrow(new IllegalStateException("registry closed"))
                .when(metrics).recordCacheLegacyPurgeScript("dryrun", "success", "unknown");

        Result<Map<String, Object>> result = controller.report(Map.of("mode", "dryrun"));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getMessage()).contains("写入失败");
    }

    @Test
    @DisplayName("TC-SM07 传入 operator 时原样写入指标（运维追溯）")
    void passesOperatorToMetric() {
        Result<Map<String, Object>> result = controller.report(Map.of(
                "mode", "execute",
                "outcome", "success",
                "operator", "admin"));

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getData()).containsEntry("operator", "admin");
        verify(metrics).recordCacheLegacyPurgeScript("execute", "success", "admin");
    }

    @Test
    @DisplayName("TC-SM08 operator 脏值被清洗：引号/换行/空格剔除，超长截断，空值兜底 unknown")
    void sanitizesOperator() {
        Result<Map<String, Object>> dirty = controller.report(Map.of(
                "mode", "dryrun",
                "operator", "ad\"min\n ops"));
        assertThat(dirty.getData()).containsEntry("operator", "adminops");

        Result<Map<String, Object>> blank = controller.report(Map.of("mode", "dryrun", "operator", "   "));
        assertThat(blank.getData()).containsEntry("operator", "unknown");

        String tooLong = "a".repeat(100);
        Result<Map<String, Object>> truncated = controller.report(Map.of("mode", "dryrun", "operator", tooLong));
        assertThat((String) truncated.getData().get("operator")).hasSize(64);
    }
}
