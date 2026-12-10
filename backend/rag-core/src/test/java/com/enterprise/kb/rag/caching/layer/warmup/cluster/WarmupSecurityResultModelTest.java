package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-36】安全结果枚举与报表模型的单测。
 *
 * <p>覆盖：6 枚举的编码/文案映射、编码反查兜底、历史（P3-34）无字段 JSON 反序列化兜底、
 * 16 参兼容构造默认值、视图字段追加不改动原有字段、JSON 往返保持枚举。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-36 安全结果枚举与报表模型")
@org.junit.jupiter.api.Tag("unit")
class WarmupSecurityResultModelTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    @DisplayName("TC-SR1 六个枚举的编码与中文文案都非空且编码唯一")
    void codesAndTextsAreUnique() {
        assertThat(WarmupSecurityResult.values()).hasSize(6);
        for (WarmupSecurityResult value : WarmupSecurityResult.values()) {
            assertThat(value.code()).isNotBlank();
            assertThat(value.text()).isNotBlank();
        }
        assertThat(java.util.Arrays.stream(WarmupSecurityResult.values()).map(WarmupSecurityResult::code))
                .doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("TC-SR2 编码反查：6 个都命中自身，null/空白落到 DISABLED_BY_CONFIG")
    void fromCodeRoundTrip() {
        for (WarmupSecurityResult value : WarmupSecurityResult.values()) {
            assertThat(WarmupSecurityResult.fromCode(value.code())).isEqualTo(value);
        }
        assertThat(WarmupSecurityResult.fromCode(null)).isEqualTo(WarmupSecurityResult.DISABLED_BY_CONFIG);
        assertThat(WarmupSecurityResult.fromCode("  ")).isEqualTo(WarmupSecurityResult.DISABLED_BY_CONFIG);
    }

    @Test
    @DisplayName("TC-SR3 P3-35 的通用 fail 编码映射为 BUILD_EXCEPTION，未知编码同样不伪装成配置关闭")
    void legacyFailCodeMapsToBuildException() {
        assertThat(WarmupSecurityResult.fromCode("fail")).isEqualTo(WarmupSecurityResult.BUILD_EXCEPTION);
        assertThat(WarmupSecurityResult.fromCode("weird-code")).isEqualTo(WarmupSecurityResult.BUILD_EXCEPTION);
        // 大小写不敏感，方便人工按日志文本回填
        assertThat(WarmupSecurityResult.fromCode("USER_DISABLED")).isEqualTo(WarmupSecurityResult.USER_DISABLED);
    }

    @Test
    @DisplayName("TC-SR4 十六参兼容构造默认 DISABLED_BY_CONFIG（P3-34/P3-35 上报点行为不变）")
    void legacyConstructorDefaultsDisabledByConfig() {
        WarmupInstanceReport report = legacyReport();
        assertThat(report.securityResult()).isEqualTo(WarmupSecurityResult.DISABLED_BY_CONFIG);
        assertThat(report.view()).containsEntry("securityResult", "disabled_by_config");
    }

    @Test
    @DisplayName("TC-SR5 视图在末尾追加安全结果，原有 17 个字段一个不少")
    void viewKeepsExistingFields() {
        Map<String, Object> body = report(WarmupSecurityResult.SUCCESS).view();
        assertThat(body).containsKeys("cmdId", "instanceId", "kbId", "triggerUserId", "state",
                "totalSamples", "successCount", "failCount", "timeoutCount", "skippedCount",
                "submitTime", "startTs", "endTs", "costMs", "successRatio", "errorSummary", "traceId");
        assertThat(body).containsEntry("securityResult", "success");
        assertThat(body).containsEntry("securityResultText", WarmupSecurityResult.SUCCESS.text());
        // 顺序：安全字段必须是最后两个，避免前端按位置解析的老代码错位
        List<String> keys = List.copyOf(body.keySet());
        assertThat(keys.subList(keys.size() - 2, keys.size()))
                .containsExactly("securityResult", "securityResultText");
    }

    @Test
    @DisplayName("TC-SR6 历史 P3-34 报表 JSON（无 securityResult）反序列化不报错并兜底")
    void legacyJsonDeserializes() throws Exception {
        String legacyJson = "{\"cmdId\":\"c-old\",\"instanceId\":\"inst-old\",\"kbId\":2,"
                + "\"triggerUserId\":7,\"state\":\"SUCCESS\",\"totalSamples\":5,\"successCount\":5,"
                + "\"failCount\":0,\"timeoutCount\":0,\"skippedCount\":0,\"submitTime\":1700000000000,"
                + "\"startTs\":1700000000100,\"endTs\":1700000001000,\"costMs\":900,"
                + "\"errorSummary\":[],\"traceId\":\"trace-old\"}";

        WarmupInstanceReport report = objectMapper.readValue(legacyJson, WarmupInstanceReport.class);

        assertThat(report.cmdId()).isEqualTo("c-old");
        assertThat(report.securityResult()).isEqualTo(WarmupSecurityResult.DISABLED_BY_CONFIG);
        assertThat(report.view()).containsEntry("securityResult", "disabled_by_config");
    }

    @Test
    @DisplayName("TC-SR7 JSON 往返保留枚举；未知字段被忽略（向前兼容）")
    void jsonRoundTripAndUnknownFields() throws Exception {
        String json = objectMapper.writeValueAsString(report(WarmupSecurityResult.USER_DISABLED));
        assertThat(json).contains("\"securityResult\":\"USER_DISABLED\"");

        WarmupInstanceReport back = objectMapper.readValue(json, WarmupInstanceReport.class);
        assertThat(back.securityResult()).isEqualTo(WarmupSecurityResult.USER_DISABLED);

        String withExtra = json.replaceFirst("\\{", "{\"futureField\":\"x\",");
        assertThat(objectMapper.readValue(withExtra, WarmupInstanceReport.class).securityResult())
                .isEqualTo(WarmupSecurityResult.USER_DISABLED);
    }

    private WarmupInstanceReport report(WarmupSecurityResult result) {
        return new WarmupInstanceReport("c-1", "inst-a", 2L, 7L, WarmupInstanceReport.STATE_SUCCESS,
                4, 3, 1, 0, 0, 1_700_000_000_000L, 1_700_000_000_100L, 1_700_000_001_000L, 900L,
                List.of("[q1] 检索无结果"), "trace-1", result);
    }

    private WarmupInstanceReport legacyReport() {
        return new WarmupInstanceReport("c-1", "inst-a", 2L, 7L, WarmupInstanceReport.STATE_SUCCESS,
                4, 3, 1, 0, 0, 1_700_000_000_000L, 1_700_000_000_100L, 1_700_000_001_000L, 900L,
                List.of("[q1] 检索无结果"), "trace-1");
    }
}
