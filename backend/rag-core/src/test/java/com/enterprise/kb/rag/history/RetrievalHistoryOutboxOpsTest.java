package com.enterprise.kb.rag.history;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.enterprise.kb.rag.dto.RagOutboxOpsResult;
import com.enterprise.kb.rag.entity.KbRagHistoryOutbox;
import com.enterprise.kb.rag.mapper.KbRagHistoryOutboxMapper;
import com.enterprise.kb.rag.mapper.KbRagQueryHistoryMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * 【P4-04】死信运维状态机：只有 DEAD 能重放/丢弃，并发只让一个人成功。
 *
 * <p><b>为什么单元测试必须覆盖状态机</b>：这些接口直接改数据库状态，写错一次就是
 * "历史记录重复落库"或"死信被永久丢弃后无法追溯"。集成测试只能验证 happy path，
 * 非 DEAD 拒绝、并发 0 行更新这类分支只有 mock mapper 才能稳定构造。</p>
 *
 * <p><b>并发口径</b>：`markReplay` 自带 {@code WHERE status='DEAD'}，返回 0 表示
 * 期间已被别人处理——用例断言这种"抢输了"的返回是失败而不是成功。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
class RetrievalHistoryOutboxOpsTest {

    private KbRagQueryHistoryMapper historyMapper;
    private KbRagHistoryOutboxMapper outboxMapper;
    private RetrievalHistoryProperties properties;
    private RetrievalHistoryOutboxService service;

    @BeforeEach
    void setUp() {
        historyMapper = mock(KbRagQueryHistoryMapper.class);
        outboxMapper = mock(KbRagHistoryOutboxMapper.class);
        properties = new RetrievalHistoryProperties();
        service = new RetrievalHistoryOutboxService(historyMapper, outboxMapper, new ObjectMapper(), properties);
        // MetricsRegistry 的静态出口需要显式初始化，否则打点为 no-op（不影响断言，但保持与生产一致）
        new com.enterprise.kb.common.metrics.MetricsRegistry(new SimpleMeterRegistry(),
                new com.enterprise.kb.common.metrics.MetricsProperties(), null);
        ReflectionTestUtils.setField(service, "spanHelper", null);
        ReflectionTestUtils.setField(service, "structLog", null);
    }

    private static KbRagHistoryOutbox row(long id, String status) {
        KbRagHistoryOutbox row = new KbRagHistoryOutbox();
        row.setOutboxId(id);
        row.setHistoryId(id + 1L);
        row.setStatus(status);
        row.setRetryCount(3);
        row.setCreateTime(LocalDateTime.now());
        return row;
    }

    @Test
    @DisplayName("TC-OO01 DEAD 记录重放：PENDING + retry_count 归零")
    void replayDeadRowSucceeds() {
        when(outboxMapper.selectById(11L)).thenReturn(row(11L, "DEAD"));
        when(outboxMapper.markReplay(eq(11L), any(LocalDateTime.class), any(LocalDateTime.class))).thenReturn(1);

        RagOutboxOpsResult result = service.replay(11L);

        assertThat(result.success()).isTrue();
        assertThat(result.previousStatus()).isEqualTo("DEAD");
        assertThat(result.currentStatus()).isEqualTo("PENDING");
        assertThat(result.action()).isEqualTo("replay");
        verify(outboxMapper).markReplay(eq(11L), any(LocalDateTime.class), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("TC-OO02 非 DEAD 记录重放被拒绝，且不写库")
    void replayNonDeadIsRejected() {
        when(outboxMapper.selectById(12L)).thenReturn(row(12L, "PENDING"));

        RagOutboxOpsResult result = service.replay(12L);

        assertThat(result.success()).isFalse();
        assertThat(result.message()).contains("仅 DEAD 状态可重放").contains("PENDING");
        verify(outboxMapper, never()).markReplay(anyLong(), any(), any());
    }

    @Test
    @DisplayName("TC-OO03 记录不存在：明确提示，不静默成功")
    void replayMissingRowFails() {
        when(outboxMapper.selectById(13L)).thenReturn(null);

        RagOutboxOpsResult result = service.replay(13L);

        assertThat(result.success()).isFalse();
        assertThat(result.message()).contains("记录不存在");
        assertThat(result.previousStatus()).isNull();
    }

    @Test
    @DisplayName("TC-OO04 并发抢输（更新 0 行）：提示状态已变化，不误报成功")
    void replayConcurrentLosesGracefully() {
        when(outboxMapper.selectById(14L)).thenReturn(row(14L, "DEAD"));
        when(outboxMapper.markReplay(eq(14L), any(LocalDateTime.class), any(LocalDateTime.class))).thenReturn(0);

        RagOutboxOpsResult result = service.replay(14L);

        assertThat(result.success()).isFalse();
        assertThat(result.message()).contains("状态已变化");
    }

    @Test
    @DisplayName("TC-OO05 丢弃写 DISCARDED 并把原因落 last_error")
    void discardWritesReason() {
        when(outboxMapper.selectById(15L)).thenReturn(row(15L, "DEAD"));
        when(outboxMapper.markDiscarded(eq(15L), anyString(), any(LocalDateTime.class))).thenReturn(1);

        RagOutboxOpsResult result = service.discard(15L, "payload 缺字段，人工确认放弃");

        assertThat(result.success()).isTrue();
        assertThat(result.currentStatus()).isEqualTo("DISCARDED");
        verify(outboxMapper).markDiscarded(eq(15L), eq("payload 缺字段，人工确认放弃"), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("TC-OO06 丢弃不填原因时补默认文案（避免 last_error 为空无法追溯）")
    void discardBlankReasonUsesDefault() {
        when(outboxMapper.selectById(16L)).thenReturn(row(16L, "DEAD"));
        when(outboxMapper.markDiscarded(eq(16L), anyString(), any(LocalDateTime.class))).thenReturn(1);

        service.discard(16L, "   ");

        verify(outboxMapper).markDiscarded(eq(16L), eq("人工丢弃（未填写原因）"), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("TC-OO07 批量重放上限 50，逐条走状态机（不绕过校验）")
    void batchReplayRespectsLimit() {
        when(outboxMapper.selectDead(50)).thenReturn(List.of(row(21L, "DEAD"), row(22L, "PENDING")));
        when(outboxMapper.selectById(21L)).thenReturn(row(21L, "DEAD"));
        when(outboxMapper.selectById(22L)).thenReturn(row(22L, "PENDING"));
        when(outboxMapper.markReplay(eq(21L), any(LocalDateTime.class), any(LocalDateTime.class))).thenReturn(1);

        List<RagOutboxOpsResult> results = service.replayBatch(999);

        // 999 被夹到 50，防止一次点爆整表
        verify(outboxMapper).selectDead(50);
        assertThat(results).hasSize(2);
        assertThat(results.get(0).success()).isTrue();
        assertThat(results.get(1).success()).as("第二条不是 DEAD，必须失败").isFalse();
    }

    @Test
    @DisplayName("TC-OO08 死信列表不返回 payload（避免响应体被大文本撑爆）")
    void listDeadLettersOmitsPayload() {
        KbRagHistoryOutbox row = row(31L, "DEAD");
        row.setPayloadJson("{\"queryText\":\"" + "x".repeat(2000) + "\"}");
        when(outboxMapper.selectDead(20)).thenReturn(List.of(row));

        List<Map<String, Object>> views = service.listDeadLetters(null);

        assertThat(views).hasSize(1);
        assertThat(views.get(0)).containsKeys("outboxId", "historyId", "status", "retryCount", "lastError");
        assertThat(views.get(0)).doesNotContainKey("payloadJson");
        assertThat(views.get(0).toString()).doesNotContain("xxxx");
    }

    @Test
    @DisplayName("TC-OO09 outboxId 为空时直接失败，不落到 SQL")
    void nullIdIsRejected() {
        assertThat(service.replay(null).success()).isFalse();
        assertThat(service.discard(null, "x").success()).isFalse();
        verify(outboxMapper, never()).selectById(any());
    }

    @Test
    @DisplayName("TC-OO10 stats() 暴露死信堆积量，作为告警口径")
    void statsExposesDeadCount() {
        when(outboxMapper.countByStatus("PENDING")).thenReturn(4L);
        when(outboxMapper.countByStatus("DEAD")).thenReturn(7L);

        Map<String, Object> stats = service.stats();

        assertThat(stats).containsKeys("config", "pendingRows", "deadRows", "successCount", "failCount");
        assertThat(stats.get("pendingRows")).isEqualTo(4L);
        assertThat(stats.get("deadRows")).isEqualTo(7L);
    }

    // ------------------------------------------------------------------
    // 【P4-05】死信自动过期丢弃（TTL 兜底）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("TC-OO11 TTL 过期：批量标 DISCARDED 并累加自动丢弃指标")
    void expiredDeadRowsAreAutoDiscarded() {
        KbRagHistoryOutbox old1 = row(31L, "DEAD");
        old1.setCreateTime(LocalDateTime.now().minusDays(10));
        KbRagHistoryOutbox old2 = row(32L, "DEAD");
        old2.setCreateTime(LocalDateTime.now().minusDays(9));
        when(outboxMapper.selectExpiredDead(any(LocalDateTime.class), eq(50))).thenReturn(List.of(old1, old2));
        when(outboxMapper.markDiscarded(anyLong(), anyString(), any(LocalDateTime.class))).thenReturn(1);

        service.autoDiscardExpired();

        verify(outboxMapper).markDiscarded(eq(31L), anyString(), any(LocalDateTime.class));
        verify(outboxMapper).markDiscarded(eq(32L), anyString(), any(LocalDateTime.class));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        new com.enterprise.kb.common.metrics.MetricsRegistry(registry,
                new com.enterprise.kb.common.metrics.MetricsProperties(), null);
        service.autoDiscardExpired();
        assertThat(registry.find("app.rag.outbox_auto_discard_total").counter()).isNotNull();
        assertThat(registry.find("app.rag.outbox_auto_discard_total").counter().count()).isEqualTo(2.0d);
    }

    @Test
    @DisplayName("TC-OO12 未过期（查询返回空）：不产生任何状态更新")
    void notExpiredRowsAreKept() {
        when(outboxMapper.selectExpiredDead(any(LocalDateTime.class), eq(50))).thenReturn(List.of());

        service.autoDiscardExpired();

        verify(outboxMapper, never()).markDiscarded(anyLong(), anyString(), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("TC-OO13 开关关闭：连查询都不发起")
    void autoDiscardCanBeDisabled() {
        properties.setAutoDiscardEnabled(false);

        service.autoDiscardExpired();

        verify(outboxMapper, never()).selectExpiredDead(any(LocalDateTime.class), any(Integer.class));
    }

    @Test
    @DisplayName("TC-OO14 状态已被人工改走（更新 0 行）：只跳过，不计数")
    void concurrentlyHandledRowsAreSkipped() {
        KbRagHistoryOutbox old = row(41L, "DEAD");
        old.setCreateTime(LocalDateTime.now().minusDays(30));
        when(outboxMapper.selectExpiredDead(any(LocalDateTime.class), eq(50))).thenReturn(List.of(old));
        when(outboxMapper.markDiscarded(anyLong(), anyString(), any(LocalDateTime.class))).thenReturn(0);

        service.autoDiscardExpired();

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        new com.enterprise.kb.common.metrics.MetricsRegistry(registry,
                new com.enterprise.kb.common.metrics.MetricsProperties(), null);
        service.autoDiscardExpired();
        assertThat(registry.find("app.rag.outbox_auto_discard_total").counter()).isNull();
    }

    @Test
    @DisplayName("TC-OO15 SQL 异常不冒泡（定时任务不能把调度线程搞挂）")
    void sqlFailureIsSwallowed() {
        when(outboxMapper.selectExpiredDead(any(LocalDateTime.class), eq(50)))
                .thenThrow(new IllegalStateException("db down"));

        service.autoDiscardExpired(); // 不抛即通过
    }

    @Test
    @DisplayName("TC-OO16 TTL 天数越界回落 7 天，并可热更新")
    void ttlDaysFallBackAndRefresh() {
        properties.setDeadLetterTtlDays(0);
        assertThat(properties.safeDeadLetterTtlDays()).isEqualTo(7);
        properties.setDeadLetterTtlDays(400);
        assertThat(properties.safeDeadLetterTtlDays()).isEqualTo(7);
        properties.setDeadLetterTtlDays(30);
        assertThat(properties.safeDeadLetterTtlDays()).isEqualTo(30);
        assertThat(properties.view()).containsEntry("deadLetterTtlDays", 30)
                .containsEntry("autoDiscardEnabled", true);
    }
}
