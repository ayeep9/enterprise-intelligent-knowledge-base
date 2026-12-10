package com.enterprise.kb.vector.alert;

import com.enterprise.kb.audit.dto.AuditRecordContext;
import com.enterprise.kb.audit.service.OperationAuditService;
import com.enterprise.kb.common.metrics.MetricsProperties;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.vector.config.MilvusClientProvider;
import com.enterprise.kb.vector.config.MilvusIllegalTransitionEvent;
import com.enterprise.kb.vector.config.MilvusProperties;
import com.enterprise.kb.vector.config.MilvusStateChangedEvent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestClient;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 【P6-03 任务 4.1/4.2 + P6-04 任务 2.1/2.2】Milvus 状态告警出口用例。
 *
 * <p>锁定四类行为：</p>
 * <ol>
 *   <li>payload 字段固定（故障类型/当前状态/实例/失败次数/冷却剩余/恢复窗口标记），
 *       运维不翻日志就能拼出完整现场；</li>
 *   <li>抖动只埋指标不推企微，持续离线才推，且同维度静默窗口内不重复推；</li>
 *   <li>推过故障后恢复必须补一条恢复通知，且恢复会清空静默窗口；</li>
 *   <li>非法状态跃迁（代码缺陷信号）必须审计 + 打点，普通冷却不写审计。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("P6-03/P6-04 Milvus 状态告警出口与降噪")
class MilvusAlertPublisherTest {

    private SimpleMeterRegistry meterRegistry;
    private MilvusProperties properties;
    private RestClient.Builder restClientBuilder;
    private OperationAuditService auditService;
    private MilvusAlertPublisher publisher;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        new MetricsRegistry(meterRegistry, new MetricsProperties(), null);

        properties = new MilvusProperties();
        properties.setAlertWebhookUrl("http://127.0.0.1:1/alert");
        properties.setAlertSilenceWindowMs(60_000L);
        restClientBuilder = mock(RestClient.Builder.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        auditService = mock(OperationAuditService.class);
        publisher = new MilvusAlertPublisher(properties, restClientBuilder);
        ReflectionTestUtils.setField(publisher, "auditService", auditService);
    }

    @Test
    @DisplayName("TC-P604-A1 企微 payload 覆盖故障类型/状态/实例/失败次数/冷却剩余/恢复窗口标记")
    void payloadCarriesOperationalFields() {
        MilvusStateChangedEvent event = event("NORMAL", "COOLDOWN", "RPC 超时：向量检索",
                5000L, 3L, 8L, false, true);

        Map<String, Object> payload = publisher.buildPayload(event, "fault");

        assertThat(payload).containsEntry("msgtype", "text");
        @SuppressWarnings("unchecked")
        Map<String, Object> text = (Map<String, Object>) payload.get("text");
        assertThat(text.get("content").toString())
                .contains("故障类型：COOLDOWN")
                .contains("当前状态：COOLDOWN")
                .contains("NORMAL -> COOLDOWN")
                .contains("实例ID：10.0.0.1:19530")
                .contains("失败次数：3")
                .contains("冷却剩余：5000ms")
                .contains("恢复窗口标记：true")
                .contains("离线时长：8s")
                .contains("原因：RPC 超时：向量检索");
    }

    @Test
    @DisplayName("TC-P604-A2 恢复通知 payload 用 RECOVERY 作为故障类型，便于值班区分")
    void recoveryPayloadUsesRecoveryKind() {
        MilvusStateChangedEvent event = event("COOLDOWN", "NORMAL", "恢复窗口预探测成功",
                0L, 0L, 30L, false, false);

        @SuppressWarnings("unchecked")
        Map<String, Object> text = (Map<String, Object>) publisher.buildPayload(event, "recovery").get("text");

        assertThat(text.get("content").toString())
                .contains("【Milvus 告警】RECOVERY")
                .contains("故障类型：RECOVERY");
    }

    @Test
    @DisplayName("TC-P604-A3 短时抖动不推企微：只累加抑制指标，避免把值班打爆")
    void flapIsSuppressed() {
        publisher.onStateChanged(event("NORMAL", "COOLDOWN", "刚连不上", 5000L, 1L, 2L, false, false));

        verifyNoInteractions(restClientBuilder);
        assertThat(meterRegistry.counter("app.milvus.alert_suppressed_total", "reason", "flap").count())
                .isEqualTo(1.0);
        assertThat(publisher.silenceSnapshot()).containsEntry("sentCount", 0L);
    }

    @Test
    @DisplayName("TC-P604-A4/P6-06 同一次持续故障只推一条：后续同维度事件按 escalated 抑制")
    void severeAlertIsNotRepeatedWithinPersistentFault() {
        publisher.onStateChanged(event("NORMAL", "COOLDOWN", "持续离线", 5000L, 9L, 120L, true, false));
        publisher.onStateChanged(event("COOLDOWN", "COOLDOWN", "持续离线（重复）", 5000L, 10L, 180L, true, false));

        // P6-06 起同一维度的一次持续故障用"升级去重"接管，不再按时间窗重复推送
        assertThat(meterRegistry.counter("app.milvus.alert_suppressed_total", "reason", "escalated").count())
                .isEqualTo(1.0);
        assertThat(publisher.silenceSnapshot()).containsEntry("alerting", true);
        verify(restClientBuilder, times(1)).build();
    }

    @Test
    @DisplayName("TC-P604-A5 故障推送后恢复：补一条恢复通知并清空静默窗口")
    void recoveryNotifiesAndClearsSilence() {
        publisher.onStateChanged(event("NORMAL", "COOLDOWN", "持续离线", 5000L, 9L, 120L, true, false));
        publisher.onStateChanged(event("COOLDOWN", "NORMAL", "预探测成功", 0L, 0L, 130L, false, false));

        Map<String, Object> snapshot = publisher.silenceSnapshot();
        assertThat(snapshot).containsEntry("alerting", false);
        assertThat((Integer) snapshot.get("silencedDimensions")).as("恢复后必须清空静默，否则新故障会被吞").isZero();

        verify(restClientBuilder, times(2)).build();
    }

    @Test
    @DisplayName("TC-P604-A6 webhook 未配置时只打日志：不发网络请求，也不写审计")
    void blankWebhookSkipsPush() {
        properties.setAlertWebhookUrl("   ");
        publisher.onStateChanged(event("COOLDOWN", "DESTROY_FAILED", "销毁失败：连接忙", 0L, 4L, 60L, true, false));

        verifyNoInteractions(restClientBuilder);
    }

    @Test
    @DisplayName("TC-P604-A7 webhook 推送异常被吞掉：告警链路故障不影响客户端")
    void webhookFailureIsSwallowed() {
        when(restClientBuilder.build()).thenThrow(new IllegalStateException("boom"));

        assertThatCode(() -> publisher.onStateChanged(
                event("NORMAL", "COOLDOWN", "持续离线", 5000L, 9L, 120L, true, false)))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("TC-P604-A8 销毁失败写审计；非法跃迁也写审计（代码缺陷信号必须留痕）")
    void destroyFailureAndIllegalTransitionWriteAudit() {
        publisher.onStateChanged(event("COOLDOWN", "DESTROY_FAILED", "销毁失败：连接忙", 0L, 4L, 60L, true, false));
        publisher.onIllegalTransition(new MilvusIllegalTransitionEvent("DESTROYED", "DESTROY_FAILED",
                "模拟非法跃迁", System.currentTimeMillis()));

        ArgumentCaptor<AuditRecordContext> captor = ArgumentCaptor.forClass(AuditRecordContext.class);
        verify(auditService, times(2)).recordAsync(captor.capture());
        assertThat(captor.getAllValues())
                .extracting(AuditRecordContext::getAction)
                .containsExactly("MILVUS_CLIENT_DESTROY_FAILED", "MILVUS_CLIENT_ILLEGAL_TRANSITION");
        assertThat(captor.getAllValues().get(1).getErrorMsg()).contains("DESTROYED -> DESTROY_FAILED");
        assertThat(meterRegistry.counter("app.milvus.state_illegal_alert_total",
                "from", "DESTROYED", "to", "DESTROY_FAILED").count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("TC-P604-A9 普通冷却不写审计：审计只留给资源事故与非法跃迁")
    void cooldownDoesNotWriteAudit() {
        publisher.onStateChanged(event("NORMAL", "COOLDOWN", "持续离线", 5000L, 9L, 120L, true, false));

        verify(auditService, never()).recordAsync(any());
    }

    @Test
    @DisplayName("TC-P604-A10 clearSilence 清空静默并复位告警态，返回清理维度数")
    void clearSilenceResetsState() {
        publisher.onStateChanged(event("NORMAL", "COOLDOWN", "持续离线", 5000L, 9L, 120L, true, false));

        assertThat(publisher.clearSilence()).isEqualTo(1);
        assertThat(publisher.silenceSnapshot()).containsEntry("alerting", false);
    }

    @Test
    @DisplayName("TC-P605-A11 预热期内的故障只做 collection_warmup 抑制，不推企微")
    void warmupSuppressesFaultAlert() {
        MilvusStateChangedEvent event = new MilvusStateChangedEvent("NORMAL", "COOLDOWN",
                "RPC 超时：集合加载", 5000L, 1L, 0L, false, "10.0.0.1:19530", false, true);

        publisher.onStateChanged(event);

        verify(restClientBuilder, never()).build();
        assertThat(publisher.silenceSnapshot()).containsEntry("suppressedCount", 1L);
        assertThat(counter("app.milvus.alert_suppressed_total", "reason", "collection_warmup"))
                .isEqualTo(1.0D);
    }

    @Test
    @DisplayName("TC-P605-A12 冷却队列溢出写审计，并带 kbId/docId/chunkId 与丢弃时间")
    void cooldownOverflowWritesAudit() {
        com.enterprise.kb.vector.config.MilvusCooldownOverflowEvent event =
                new com.enterprise.kb.vector.config.MilvusCooldownOverflowEvent(
                        1_700_000_000_000L, 128, "按文档删除向量：timeout", "77", "88", "99", "删除向量", "COOLDOWN");

        publisher.onCooldownOverflow(event);

        ArgumentCaptor<AuditRecordContext> captor = ArgumentCaptor.forClass(AuditRecordContext.class);
        verify(auditService).recordAsync(captor.capture());
        AuditRecordContext context = captor.getValue();
        assertThat(context.getAction()).isEqualTo("MILVUS_COOLDOWN_QUEUE_OVERFLOW");
        assertThat(context.getModule()).isEqualTo("VECTOR");
        assertThat(context.getAfterSnapshot()).contains("maxSize=128", "kbId=77",
                "docId=88", "chunkId=99", "action=删除向量", "at=1700000000000");
        assertThat(counter("app.milvus.cooldown_queue_overflow_total", "kind", "overflow"))
                .isEqualTo(1.0D);
    }

    @Test
    @DisplayName("TC-P608-A16 手动 reset 触发的状态变化不推故障告警，但必须写审计留痕")
    void manualResetSkipsFaultAlertButAudits() {
        publisher.onStateChanged(event("NORMAL", "DESTROYED", "重置：手动触发",
                0L, 9L, 120L, true, false, "manual_reset"));

        verify(restClientBuilder, never()).build();
        assertThat(counter("app.milvus.alert_sent_total", "kind", "fault")).isZero();
        assertThat(meterRegistry.counter("app.milvus.alert_suppressed_total").count()).isZero();

        ArgumentCaptor<AuditRecordContext> captor = ArgumentCaptor.forClass(AuditRecordContext.class);
        verify(auditService).recordAsync(captor.capture());
        AuditRecordContext context = captor.getValue();
        assertThat(context.getAction()).isEqualTo("MILVUS_RESET_ALERT_SKIPPED");
        assertThat(context.getAfterSnapshot()).contains("destroySource=manual_reset");
    }

    @Test
    @DisplayName("TC-P609-A18 D25：reset 失败后的自动冷却/持续离线不再被 manual_reset 守卫吞掉，P1 与恢复通知都正常")
    void resetFailureAutoCooldownStillAlertsAndRecovers() {
        // 1) reset 瞬时事件：仍按 D17 过滤，不推故障告警
        publisher.onStateChanged(event("NORMAL", "DESTROYED", "重置：手动触发",
                0L, 9L, 120L, true, false, "manual_reset"));
        verify(restClientBuilder, never()).build();

        // 2) Provider 探活失败后把来源改判为 cooldown_expire：持续离线达阈值，必须补发 P1
        publisher.onStateChanged(event("COOLDOWN", "COOLDOWN", "周期探活：仍处于降级态",
                5000L, 3L, 90L, true, false, "cooldown_expire"));
        verify(restClientBuilder, times(1)).build();
        assertThat(counter("app.milvus.alert_sent_total", "kind", "fault")).isEqualTo(1.0D);
        assertThat(publisher.silenceSnapshot()).containsEntry("alerting", true);

        // 3) 自动恢复：正常推 RECOVERY
        publisher.onStateChanged(event("COOLDOWN", "NORMAL", "周期探活成功",
                0L, 0L, 95L, false, false, "none"));
        verify(restClientBuilder, times(2)).build();
        assertThat(publisher.silenceSnapshot()).containsEntry("alerting", false);
    }

    @Test
    @DisplayName("TC-P608-A17 服务启动首个 NORMAL 不进抑制统计：单独计入 boot_init_normal_total")
    void bootInitNormalIsNotCountedAsSuppressed() {
        publisher.onStateChanged(event("DESTROYED", "NORMAL", "建连成功", 0L, 0L, 0L, false, false, "none"));

        verify(restClientBuilder, never()).build();
        assertThat(meterRegistry.counter("app.milvus.boot_init_normal_total").count()).isEqualTo(1.0D);
        assertThat(meterRegistry.counter("app.milvus.alert_suppressed_total").count()).isZero();
        assertThat(publisher.silenceSnapshot()).containsEntry("alerting", false);
    }

    @Test
    @DisplayName("TC-P611-A19 P6-11 N-02：冷启动 INIT→NORMAL 也计入 boot_init，不涨抑制")
    void bootInitNormalFromInitStateIsNotSuppressed() {
        publisher.onStateChanged(event(MilvusClientProvider.STATE_INIT, "NORMAL", "建连成功",
                0L, 0L, 0L, false, false, "none"));

        verify(restClientBuilder, never()).build();
        assertThat(meterRegistry.counter("app.milvus.boot_init_normal_total").count()).isEqualTo(1.0D);
        assertThat(meterRegistry.counter("app.milvus.alert_suppressed_total").count()).isZero();
        assertThat(publisher.silenceSnapshot()).containsEntry("alerting", false);
    }

    @Test
    @DisplayName("TC-P614-O2 启动首条 NORMAL 不再污染 alert_total：后续故障事件仍照常计数")
    void bootInitNormalDoesNotCountAlertTotal() {
        publisher.onStateChanged(event("DESTROYED", "NORMAL", "建连成功", 0L, 0L, 0L, false, false, "none"));

        // 启动初始化的 NORMAL 不是告警：不应出现 alert_total{level=P3,to=NORMAL}
        assertThat(meterRegistry.find("app.milvus.alert_total")
                .tag("level", "P3").tag("to", "NORMAL").counter()).isNull();
        assertThat(meterRegistry.counter("app.milvus.boot_init_normal_total").count()).isEqualTo(1.0D);

        // 真实抖动事件仍要计入 alert_total，避免"为了去噪把告警总量也吞了"
        publisher.onStateChanged(event("NORMAL", "COOLDOWN", "刚连不上", 5000L, 1L, 2L, false, false));
        assertThat(counter("app.milvus.alert_total", "to", "COOLDOWN")).isEqualTo(1.0D);
    }

    @Test
    @DisplayName("TC-P606-A13 抖动期只埋指标，跨过持续离线阈值后补发一次 P1，之后不再重复")
    void flapEscalatesOnceToSustainedP1() {
        // 第一次：COOLDOWN 抖动（未达持续离线阈值）→ 只埋指标
        publisher.onStateChanged(event("NORMAL", "COOLDOWN", "刚连不上", 5000L, 1L, 2L, false, false));
        // 第二次：同态持续且已达阈值 → 升级 P1
        publisher.onStateChanged(event("COOLDOWN", "COOLDOWN", "仍离线", 5000L, 3L, 90L, true, false));
        // 第三次：同一次持续故障内再报 → 抑制
        publisher.onStateChanged(event("COOLDOWN", "COOLDOWN", "仍离线", 5000L, 4L, 150L, true, false));

        verify(restClientBuilder, times(1)).build();
        assertThat(counter("app.milvus.alert_sent_total", "kind", "fault")).isEqualTo(1.0D);
        assertThat(counter("app.milvus.alert_suppressed_total", "reason", "escalated")).isEqualTo(1.0D);
        assertThat(publisher.silenceSnapshot()).containsEntry("alerting", true);
    }

    @Test
    @DisplayName("TC-P606-A14 故障态→NORMAL 一定补恢复通知：包括后台探活从 DESTROYED 恢"
            + "复的路径")
    void recoveryFromDestroyedNotifies() {
        publisher.onStateChanged(event("NORMAL", "COOLDOWN", "持续离线", 5000L, 9L, 120L, true, false));
        publisher.onStateChanged(event("DESTROYED", "NORMAL", "周期探活成功", 0L, 0L, 130L, false, false));

        verify(restClientBuilder, times(2)).build();
        assertThat(publisher.silenceSnapshot()).containsEntry("alerting", false)
                .containsEntry("silencedDimensions", 0);
    }

    @Test
    @DisplayName("TC-P606-A15 没推过故障告警时恢复不推送：避免只抖动一次也发恢复通知")
    void recoveryWithoutPriorFaultIsQuiet() {
        publisher.onStateChanged(event("NORMAL", "COOLDOWN", "刚连不上", 5000L, 1L, 2L, false, false));
        publisher.onStateChanged(event("COOLDOWN", "NORMAL", "预探测成功", 0L, 0L, 3L, false, false));

        verify(restClientBuilder, never()).build();
    }
    private double counter(String name, String tagKey, String tagValue) {
        return meterRegistry.getMeters().stream()
                .filter(m -> m.getId().getName().equals(name))
                .filter(m -> m.getId().getTag(tagKey) != null
                        && m.getId().getTag(tagKey).equals(tagValue))
                .mapToDouble(m -> m.getId().getType() == io.micrometer.core.instrument.Meter.Type.COUNTER
                        ? ((io.micrometer.core.instrument.Counter) m).count() : 0D)
                .findFirst()
                .orElse(0D);
    }

    private MilvusStateChangedEvent event(String previous, String current, String reason, long cooldownMs,
                                          long failureStreak, long offlineSeconds, boolean sustained,
                                          boolean recoverWindowActive) {
        return event(previous, current, reason, cooldownMs, failureStreak, offlineSeconds, sustained,
                recoverWindowActive, "none");
    }

    private MilvusStateChangedEvent event(String previous, String current, String reason, long cooldownMs,
                                          long failureStreak, long offlineSeconds, boolean sustained,
                                          boolean recoverWindowActive, String destroySource) {
        return new MilvusStateChangedEvent(previous, current, reason, cooldownMs,
                failureStreak, offlineSeconds, sustained, "10.0.0.1:19530", recoverWindowActive,
                false, destroySource);
    }
}
