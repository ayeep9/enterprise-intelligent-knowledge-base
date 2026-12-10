package com.enterprise.kb.rag.history;

import com.enterprise.kb.common.metrics.MetricsProperties;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.rag.entity.KbRagHistoryOutbox;
import com.enterprise.kb.rag.entity.KbRagQueryHistory;
import com.enterprise.kb.rag.mapper.KbRagHistoryOutboxMapper;
import com.enterprise.kb.rag.mapper.KbRagQueryHistoryMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P4-03】检索历史异步落库兜底单元测试。
 *
 * <p>覆盖三类行为：直写成功、直写失败转本地消息表、重试成功/超限转死信。
 * 断言重点是"<b>任何失败都不向上抛</b>"——历史是旁路数据，不能拖垮问答响应。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("RetrievalHistoryOutboxService：历史落库重试与死信")
class RetrievalHistoryAsyncServiceTest {

    private KbRagQueryHistoryMapper historyMapper;

    private KbRagHistoryOutboxMapper outboxMapper;

    private RetrievalHistoryProperties properties;

    private RetrievalHistoryOutboxService service;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        MetricsRegistry.reset();
        new MetricsRegistry(new SimpleMeterRegistry(), new MetricsProperties(), null);
        historyMapper = mock(KbRagQueryHistoryMapper.class);
        outboxMapper = mock(KbRagHistoryOutboxMapper.class);
        properties = new RetrievalHistoryProperties();
        properties.setEnabled(true);
        properties.setMaxRetries(2);
        properties.setRetryIntervalMs(5000L);
        properties.setRetryBatchSize(10);
        properties.setDeadLetterThreshold(5);
        service = new RetrievalHistoryOutboxService(historyMapper, outboxMapper, objectMapper, properties);
    }

    @Test
    @DisplayName("TC-RH01 直写成功：insert 一次，不落 outbox")
    void savesDirectlyWhenInsertWorks() {
        service.saveOrEnqueue(history());

        verify(historyMapper, times(1)).insert(any(KbRagQueryHistory.class));
        verify(outboxMapper, never()).insert(any(KbRagHistoryOutbox.class));
        Map<String, Object> stats = service.stats();
        assertThat(stats.get("successCount")).isEqualTo(1L);
        assertThat(stats.get("failCount")).isEqualTo(0L);
    }

    @Test
    @DisplayName("TC-RH02 直写失败：不抛异常，落 outbox 且 retryCount=0")
    void enqueuesWhenInsertFails() {
        when(historyMapper.insert(any(KbRagQueryHistory.class)))
                .thenThrow(new IllegalStateException("db down"));

        service.saveOrEnqueue(history());

        ArgumentCaptor<KbRagHistoryOutbox> captor = ArgumentCaptor.forClass(KbRagHistoryOutbox.class);
        verify(outboxMapper, times(1)).insert(captor.capture());
        KbRagHistoryOutbox row = captor.getValue();
        assertThat(row.getStatus()).isEqualTo(KbRagHistoryOutboxMapper.STATUS_PENDING);
        assertThat(row.getRetryCount()).isZero();
        assertThat(row.getHistoryId()).isEqualTo(1001L);
        assertThat(row.getPayloadJson()).contains("annual leave");
        assertThat(row.getLastError()).contains("db down");
        assertThat(service.stats().get("failCount")).isEqualTo(1L);
    }

    @Test
    @DisplayName("TC-RH03 重试成功：insert 后删除 outbox 行并计数")
    void retrySucceeds() throws Exception {
        KbRagHistoryOutbox row = outboxRow(7L, 0);
        when(outboxMapper.selectDue(any(LocalDateTime.class), anyInt())).thenReturn(List.of(row));

        service.retryPending();

        verify(historyMapper, atLeastOnce()).insert(any(KbRagQueryHistory.class));
        verify(outboxMapper, times(1)).deleteById(7L);
        assertThat(service.stats().get("retrySuccessCount")).isEqualTo(1L);
    }

    @Test
    @DisplayName("TC-RH04 重试再次失败且未超限：顺延 next_retry_at")
    void retryFailsAndSchedulesNextRound() throws Exception {
        KbRagHistoryOutbox row = outboxRow(8L, 0);
        row.setRetryCount(0);
        when(outboxMapper.selectDue(any(LocalDateTime.class), anyInt())).thenReturn(List.of(row));
        when(historyMapper.insert(any(KbRagQueryHistory.class)))
                .thenThrow(new IllegalStateException("still down"));

        service.retryPending();

        verify(outboxMapper, times(1)).markRetried(eq(8L), eq(1), anyString(), any(LocalDateTime.class),
                any(LocalDateTime.class));
        verify(outboxMapper, never()).markDead(anyLong(), anyString(), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("TC-RH05 重试达到上限：标记 DEAD 停止重试")
    void retryExceedsMaxRetriesMarksDead() throws Exception {
        KbRagHistoryOutbox row = outboxRow(9L, 2);
        when(outboxMapper.selectDue(any(LocalDateTime.class), anyInt())).thenReturn(List.of(row));
        when(historyMapper.insert(any(KbRagQueryHistory.class)))
                .thenThrow(new IllegalStateException("still down"));

        service.retryPending();

        verify(outboxMapper, times(1)).markDead(eq(9L), anyString(), any(LocalDateTime.class));
        verify(outboxMapper, never()).markRetried(anyLong(), anyInt(), anyString(), any(LocalDateTime.class),
                any(LocalDateTime.class));
        assertThat(service.stats().get("deadCount")).isEqualTo(1L);
    }

    @Test
    @DisplayName("TC-RH06 总开关关闭：不写库也不落 outbox")
    void disabledDoesNothing() {
        properties.setEnabled(false);

        service.saveOrEnqueue(history());

        verify(historyMapper, never()).insert(any(KbRagQueryHistory.class));
        verify(outboxMapper, never()).insert(any(KbRagHistoryOutbox.class));
    }

    @Test
    @DisplayName("TC-RH07 扫描器异常不外抛（selectDue 抛错时只 WARN）")
    void scanFailureIsSwallowed() {
        when(outboxMapper.selectDue(any(LocalDateTime.class), anyInt()))
                .thenThrow(new IllegalStateException("scan failed"));

        service.retryPending();

        assertThat(service.stats().get("config")).isNotNull();
    }

    @Test
    @DisplayName("TC-RH08 死信堆积达到阈值：统计 deadRows 并只告警一次")
    void deadLetterThresholdAlertedOnce() {
        when(outboxMapper.countByStatus(KbRagHistoryOutboxMapper.STATUS_DEAD)).thenReturn(9L);
        when(outboxMapper.selectDue(any(LocalDateTime.class), anyInt())).thenReturn(List.of());

        service.retryPending();
        service.retryPending();

        assertThat(service.stats().get("deadRows")).isEqualTo(9L);
        assertThat(service.stats().get("deadAlerted")).isEqualTo(true);
    }

    private KbRagQueryHistory history() {
        KbRagQueryHistory history = new KbRagQueryHistory();
        history.setId(1001L);
        history.setUserId(1L);
        history.setSessionId("sess-1");
        history.setQueryText("annual leave policy");
        history.setStatus("success");
        history.setElapsedMs(120L);
        return history;
    }

    private KbRagHistoryOutbox outboxRow(Long outboxId, int retryCount) throws Exception {
        KbRagHistoryOutbox row = new KbRagHistoryOutbox();
        row.setOutboxId(outboxId);
        row.setHistoryId(1001L);
        row.setStatus(KbRagHistoryOutboxMapper.STATUS_PENDING);
        row.setRetryCount(retryCount);
        row.setNextRetryAt(LocalDateTime.now().minusSeconds(1));
        row.setPayloadJson(objectMapper.writeValueAsString(history()));
        return row;
    }
}
