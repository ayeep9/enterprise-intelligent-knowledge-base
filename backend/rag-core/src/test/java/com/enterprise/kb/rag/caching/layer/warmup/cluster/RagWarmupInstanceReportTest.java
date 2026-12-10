package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-34】实例上报快照模型单测。
 *
 * <p>覆盖：成功率的边界（0/部分/全部）、终态判定、错误摘要不可变、视图字段完整性、
 * Jackson 往返序列化（Redis Hash 里存的就是这份 JSON）。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-34 预热实例上报快照")
@org.junit.jupiter.api.Tag("unit")
class RagWarmupInstanceReportTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    @DisplayName("TC-WR1 运行态不是终态且成功率为 0")
    void runningIsNotFinished() {
        WarmupInstanceReport report = report(WarmupInstanceReport.STATE_RUNNING, 0, 0, 0, 0L, List.of());
        assertThat(report.finished()).isFalse();
        assertThat(report.successRatio()).isZero();
        assertThat(report.view()).containsEntry("state", WarmupInstanceReport.STATE_RUNNING);
    }

    @Test
    @DisplayName("TC-WR2 成功率按已处理条数计算并保留三位小数")
    void successRatioRounded() {
        WarmupInstanceReport report = report(WarmupInstanceReport.STATE_SUCCESS, 2, 1, 0, 12L, List.of());
        // 2 / 3 = 0.666...
        assertThat(report.successRatio()).isCloseTo(0.667D, org.assertj.core.data.Offset.offset(1e-3));
        assertThat(report.view()).containsEntry("successRatio", 0.667D);
    }

    @Test
    @DisplayName("TC-WR3 全部失败时成功率为 0，全部成功时为 1")
    void ratioBoundaries() {
        assertThat(report(WarmupInstanceReport.STATE_FAIL, 0, 3, 0, 5L, List.of()).successRatio()).isZero();
        assertThat(report(WarmupInstanceReport.STATE_SUCCESS, 3, 0, 0, 5L, List.of()).successRatio())
                .isEqualTo(1D);
    }

    @Test
    @DisplayName("TC-WR4 三种终态都判定为 finished")
    void terminalStates() {
        assertThat(report(WarmupInstanceReport.STATE_SUCCESS, 1, 0, 0, 1L, List.of()).finished()).isTrue();
        assertThat(report(WarmupInstanceReport.STATE_FAIL, 0, 1, 0, 1L, List.of()).finished()).isTrue();
        assertThat(report(WarmupInstanceReport.STATE_CANCELLED, 0, 0, 0, 1L, List.of()).finished()).isTrue();
    }

    @Test
    @DisplayName("TC-WR5 视图包含集群汇总需要的全部字段")
    void viewContainsAllFields() {
        WarmupInstanceReport report = report(WarmupInstanceReport.STATE_SUCCESS, 2, 0, 1, 30L,
                List.of("[q1] 检索无结果"));
        Map<String, Object> view = report.view();
        assertThat(view).containsKeys("cmdId", "instanceId", "kbId", "triggerUserId", "state",
                "totalSamples", "successCount", "failCount", "timeoutCount", "skippedCount",
                "submitTime", "startTs", "endTs", "costMs", "errorSummary", "traceId", "successRatio");
        assertThat(view).containsEntry("cmdId", "c-1");
    }

    @Test
    @DisplayName("TC-WR6 Jackson 往返（Redis 里存的就是这份 JSON）")
    void jsonRoundTrip() throws Exception {
        WarmupInstanceReport origin = report(WarmupInstanceReport.STATE_SUCCESS, 2, 1, 1, 42L,
                List.of("[q2] 写入本地 L1 未成功"));
        String json = objectMapper.writeValueAsString(origin);
        WarmupInstanceReport back = objectMapper.readValue(json, WarmupInstanceReport.class);
        assertThat(back).isEqualTo(origin);
        assertThat(back.errorSummary()).containsExactly("[q2] 写入本地 L1 未成功");
        assertThat(back.state()).isEqualTo(WarmupInstanceReport.STATE_SUCCESS);

        // summary 是给日志用的单行文本，不能抛异常
        assertThat(origin.summary()).contains("c-1").contains("SUCCESS");
    }

    private WarmupInstanceReport report(String state, int success, int fail, int timeout, long costMs,
                                        List<String> errors) {
        return new WarmupInstanceReport("c-1", "inst-1", 2L, 7L, state, 5, success, fail, timeout,
                1, 1_700_000_000_000L, 1_700_000_000_100L,
                WarmupInstanceReport.STATE_RUNNING.equals(state) ? 0L : 1_700_000_001_000L,
                costMs, errors, "trace-1");
    }
}
