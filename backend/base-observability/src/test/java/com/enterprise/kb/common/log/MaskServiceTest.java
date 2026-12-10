package com.enterprise.kb.common.log;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【E-10】脱敏服务测试。
 *
 * <p>重点：①六类预置规则的遮罩效果；②白名单字段不被误伤；③<b>不修改原始对象</b>
 * （Bean 脱敏返回新 Map，原 Bean 字段保持原值）；④脱敏关闭时逐字透传。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("E-10 日志脱敏服务")
class MaskServiceTest {

    private static MaskService enabledService() {
        StructLogProperties properties = new StructLogProperties();
        properties.setEnabled(true);
        properties.setMaskEnabled(true);
        return new MaskService(properties);
    }

    @Test
    @DisplayName("TC-MS01 手机号 / 身份证 / 邮箱 / 银行卡被遮罩且保留可辨识前后缀")
    void masksPii() {
        MaskService service = enabledService();

        assertThat(service.maskValue("mobile", "13812345678")).isEqualTo("138****5678");
        assertThat(service.maskValue("idCard", "110101199003078888")).isEqualTo("110101********8888");
        assertThat(service.maskValue("email", "zhangsan@example.com")).isEqualTo("zh***@example.com");
        assertThat(service.maskValue("card", "6222021234567890123")).isEqualTo("6222********0123");
    }

    @Test
    @DisplayName("TC-MS02 token / 密钥类键值对整体遮罩")
    void masksCredentials() {
        MaskService service = enabledService();

        assertThat(service.maskValue(null, "token=abcdef1234567890")).isEqualTo("token=***");
        assertThat(service.maskValue(null, "password=pa55word")).isEqualTo("password=***");
        assertThat(service.maskValue(null, "apiKey: sk-1234567890")).isEqualTo("apiKey: ***");
    }

    @Test
    @DisplayName("TC-MS03 白名单字段不脱敏（traceId / errorCode 是链路标识）")
    void whitelistIsRespected() {
        MaskService service = enabledService();

        assertThat(service.maskValue("traceId", "13812345678")).isEqualTo("13812345678");
        assertThat(service.maskValue("errorCode", "10001")).isEqualTo("10001");
        assertThat(service.shouldRecord("traceId")).isFalse();
        assertThat(service.shouldRecord("mobile")).isTrue();
    }

    @Test
    @DisplayName("TC-MS04 脱敏开关关闭时逐字透传")
    void disabledPassthrough() {
        StructLogProperties properties = new StructLogProperties();
        properties.setEnabled(true);
        properties.setMaskEnabled(false);
        MaskService service = new MaskService(properties);

        assertThat(service.active()).isFalse();
        assertThat(service.maskValue("mobile", "13812345678")).isEqualTo("13812345678");
    }

    @Test
    @DisplayName("TC-MS05 空值与 null 直接放行，不抛异常")
    void nullAndBlankPassThrough() {
        MaskService service = enabledService();

        assertThat(service.maskValue("mobile", null)).isNull();
        assertThat(service.maskValue("mobile", "")).isEmpty();
        assertThat(service.maskMap(null)).isEmpty();
        assertThat(service.maskBean(null)).isEmpty();
    }

    @Test
    @DisplayName("TC-MS06 Map 脱敏返回新对象，嵌套 Map / 集合递归处理")
    void masksNestedMap() {
        MaskService service = enabledService();
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("mobile", "13812345678");
        source.put("traceId", "abc123");
        source.put("nested", Map.of("email", "lisi@example.com"));
        source.put("list", new ArrayList<>(List.of("13800001111")));

        Map<String, Object> masked = service.maskMap(source);

        assertThat(masked.get("mobile")).isEqualTo("138****5678");
        assertThat(masked.get("traceId")).isEqualTo("abc123");
        assertThat(String.valueOf(masked.get("nested"))).contains("li***@example.com");
        assertThat(String.valueOf(masked.get("list"))).contains("138****1111");
        // 原 Map 未被修改
        assertThat(source.get("mobile")).isEqualTo("13812345678");
    }

    @Test
    @DisplayName("TC-MS07 Bean 脱敏不改原对象，返回新 Map")
    void masksBeanWithoutMutation() {
        MaskService service = enabledService();
        Credential bean = new Credential("13812345678", "pa55word", "trace-1");

        Map<String, Object> masked = service.maskBean(bean);

        assertThat(masked.get("mobile")).isEqualTo("138****5678");
        assertThat(String.valueOf(masked.get("password"))).contains("***");
        assertThat(masked.get("traceId")).isEqualTo("trace-1");
        assertThat(bean.getMobile()).isEqualTo("13812345678");
        assertThat(bean.getPassword()).isEqualTo("pa55word");
    }

    @Test
    @DisplayName("TC-MS08 非法正则规则被跳过，合法规则仍生效，不抛异常")
    void invalidRegexFailOpen() {
        StructLogProperties properties = new StructLogProperties();
        properties.setEnabled(true);
        properties.setMaskEnabled(true);
        properties.setRules(List.of(new MaskRule(null, "([a-z", "***"),
                new MaskRule(null, "\\d{11}", "***")));
        MaskService service = new MaskService(properties);

        assertThat(service.maskValue("mobile", "13812345678")).isEqualTo("***");
    }

    @Test
    @DisplayName("TC-MS09 自定义 fieldName 规则只作用于同名字段")
    void fieldScopedRule() {
        StructLogProperties properties = new StructLogProperties();
        properties.setEnabled(true);
        properties.setMaskEnabled(true);
        properties.setRules(List.of(new MaskRule("mobile", ".+", "[hidden]")));
        MaskService service = new MaskService(properties);

        assertThat(service.maskValue("mobile", "13812345678")).isEqualTo("[hidden]");
        assertThat(service.maskValue("email", "13812345678")).isEqualTo("13812345678");
    }

    /**
     * 测试用凭证 Bean。
     */
    @lombok.Getter
    @lombok.AllArgsConstructor
    static class Credential {

        private final String mobile;

        private final String password;

        private final String traceId;
    }

    @Test
    @DisplayName("TC-MS10 Bean 含 LocalDateTime 也能脱敏（复用 JavaTime 模块，不再整体跳过）")
    void maskBeanHandlesJavaTime() {
        MaskService service = enabledService();
        TimestampedBean bean = new TimestampedBean();
        bean.setMobile("13812345678");
        bean.setCreatedAt(java.time.LocalDateTime.of(2026, 11, 15, 11, 0, 0));

        java.util.Map<String, Object> masked = service.maskBean(bean);

        assertThat(masked).containsKey("mobile");
        assertThat(masked).containsKey("createdAt");
        assertThat(String.valueOf(masked.get("mobile"))).isEqualTo("138****5678");
    }

    /** 测试用 Bean：带 Java 8 时间类型，复现真实 Result[data].user.lastLoginTime 结构。 */
    static class TimestampedBean {
        private String mobile;
        private java.time.LocalDateTime createdAt;

        public String getMobile() {
            return mobile;
        }

        public void setMobile(String mobile) {
            this.mobile = mobile;
        }

        public java.time.LocalDateTime getCreatedAt() {
            return createdAt;
        }

        public void setCreatedAt(java.time.LocalDateTime createdAt) {
            this.createdAt = createdAt;
        }
    }
}
