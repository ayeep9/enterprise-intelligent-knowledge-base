package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-35】集群预热指令的版本兼容单测。
 *
 * <p>升级到 v2 之后，线上可能仍有 v1 报文在飞：v1 必须能被正常解析、正常执行，
 * 只是不注入受限安全上下文。这里用固定 JSON 文本锁定"线上真实存在的报文形态"。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-35 集群预热指令版本兼容")
@org.junit.jupiter.api.Tag("unit")
class WarmupClusterCmdVersionTest {

    /** v1 报文：P3-33 的原始形态，没有 tenantId 字段。 */
    private static final String V1_JSON = "{\"version\":1,\"cmdId\":\"c-v1\",\"kbId\":2,"
            + "\"triggerUserId\":7,\"topK\":5,\"windowDays\":null,\"submitTime\":1000,"
            + "\"expireAt\":9999999999999,\"traceId\":\"t-v1\",\"senderInstanceId\":\"inst-A\"}";

    /** v2 报文：多一个 triggerUserTenantId。 */
    private static final String V2_JSON = "{\"version\":2,\"cmdId\":\"c-v2\",\"kbId\":2,"
            + "\"triggerUserId\":7,\"topK\":5,\"windowDays\":3,\"submitTime\":1000,"
            + "\"expireAt\":9999999999999,\"traceId\":\"t-v2\",\"senderInstanceId\":\"inst-A\","
            + "\"triggerUserTenantId\":11}";

    private RagWarmupClusterCodec codec;

    @BeforeEach
    void setUp() {
        codec = new RagWarmupClusterCodec(new ObjectMapper());
    }

    @Test
    @DisplayName("TC-CV35-1 v1 报文可解析且受支持，但不具备安全上下文能力")
    void v1DecodedAndSupported() {
        WarmupClusterCmd cmd = codec.decode(V1_JSON);
        assertThat(cmd.version()).isEqualTo(WarmupClusterCmd.LEGACY_VERSION);
        assertThat(cmd.supported()).isTrue();
        assertThat(cmd.securityCapable()).isFalse();
        assertThat(cmd.triggerUserTenantId()).isNull();
        assertThat(cmd.cmdId()).isEqualTo("c-v1");
        assertThat(cmd.hasTriggerUser()).isTrue();
    }

    @Test
    @DisplayName("TC-CV35-2 v2 报文可解析，携带租户位且具备安全上下文能力")
    void v2DecodedWithTenant() {
        WarmupClusterCmd cmd = codec.decode(V2_JSON);
        assertThat(cmd.version()).isEqualTo(WarmupClusterCmd.CURRENT_VERSION);
        assertThat(cmd.supported()).isTrue();
        assertThat(cmd.securityCapable()).isTrue();
        assertThat(cmd.triggerUserTenantId()).isEqualTo(11L);
    }

    @Test
    @DisplayName("TC-CV35-3 10 参构造器（存量调用方）仍可用，租户位补 null")
    void legacyConstructorStillWorks() {
        WarmupClusterCmd cmd = new WarmupClusterCmd(WarmupClusterCmd.LEGACY_VERSION, "c-1", 2L, 7L, 5,
                null, 1000L, 9999999999999L, "t", "inst-A");
        assertThat(cmd.triggerUserTenantId()).isNull();
        assertThat(cmd.supported()).isTrue();
        assertThat(cmd.securityCapable()).isFalse();
    }

    @Test
    @DisplayName("TC-CV35-4 of() 产出 v2 报文，ofWithTenant() 额外带租户")
    void factoriesProduceCurrentVersion() {
        WarmupClusterCmd plain = WarmupClusterCmd.of(2L, 7L, 5, null, 60, "t", "inst-A");
        assertThat(plain.version()).isEqualTo(WarmupClusterCmd.CURRENT_VERSION);
        assertThat(plain.triggerUserTenantId()).isNull();

        WarmupClusterCmd withTenant = WarmupClusterCmd.ofWithTenant(2L, 7L, 5, null, 60, "t",
                "inst-A", 11L);
        assertThat(withTenant.triggerUserTenantId()).isEqualTo(11L);
        assertThat(withTenant.securityCapable()).isTrue();
    }

    @Test
    @DisplayName("TC-CV35-5 未知版本（v3）不受支持，避免误解析未来报文")
    void unknownVersionRejected() {
        WarmupClusterCmd cmd = new WarmupClusterCmd(3, "c-3", 2L, 7L, 5, null, 1000L,
                9999999999999L, "t", "inst-A");
        assertThat(cmd.supported()).isFalse();
    }

    @Test
    @DisplayName("TC-CV35-6 v2 报文编码后可原样解码（租户位不丢）")
    void v2RoundTripKeepsTenant() {
        WarmupClusterCmd cmd = WarmupClusterCmd.ofWithTenant(2L, 7L, 5, 3, 60, "t-rt",
                "inst-A", 21L);
        WarmupClusterCmd decoded = codec.decode(codec.encode(cmd));
        assertThat(decoded.version()).isEqualTo(WarmupClusterCmd.CURRENT_VERSION);
        assertThat(decoded.triggerUserTenantId()).isEqualTo(21L);
        assertThat(decoded.cmdId()).isEqualTo(cmd.cmdId());
        assertThat(decoded.traceId()).isEqualTo("t-rt");
    }

    @Test
    @DisplayName("TC-CV35-7 系统身份（triggerUserId=0）不视为有效触发者")
    void systemUserHasNoTriggerUser() {
        WarmupClusterCmd cmd = WarmupClusterCmd.of(2L, 0L, 5, null, 60, "t", "inst-A");
        assertThat(cmd.hasTriggerUser()).isFalse();
        assertThat(WarmupClusterCmd.of(2L, null, 5, null, 60, "t", "inst-A").hasTriggerUser()).isFalse();
    }
}
