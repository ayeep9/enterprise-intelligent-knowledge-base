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

import com.enterprise.kb.common.metrics.MetricsProperties;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.rag.entity.KbRagHistoryOutbox;
import com.enterprise.kb.rag.mapper.KbRagHistoryOutboxMapper;
import com.enterprise.kb.rag.mapper.KbRagQueryHistoryMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * 【P4-06】死信丢弃前 CSV 兜底导出。
 *
 * <p><b>为什么必须单测而不是只跑集成</b>：三条分支（开关开、开关关、导出失败）里，
 * "导出失败仍要继续丢弃"是最容易被写成"抛出异常中断循环"的一条——线上表现就是
 * 磁盘满时整批死信永远丢不掉、堆积告警一直响。只有把目录构造成不可写才能稳定复现。</p>
 *
 * <p><b>为什么断言 BOM</b>：运维用 Excel 双击打开备份文件，没有 BOM 时中文会乱码，
 * 一份"看起来乱码"的备份等于没有备份。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
class RetrievalHistoryOutboxExportTest {

    @TempDir
    Path tempDir;

    private KbRagHistoryOutboxMapper outboxMapper;
    private RetrievalHistoryProperties properties;
    private RetrievalHistoryOutboxService service;
    private SimpleMeterRegistry registry;

    @BeforeEach
    void setUp() {
        outboxMapper = mock(KbRagHistoryOutboxMapper.class);
        properties = new RetrievalHistoryProperties();
        properties.setDeadLetterExportDir(tempDir.toString());
        properties.setAutoDiscardExportBefore(true);
        service = new RetrievalHistoryOutboxService(mock(KbRagQueryHistoryMapper.class), outboxMapper,
                new ObjectMapper(), properties);
        registry = new SimpleMeterRegistry();
        new MetricsRegistry(registry, new MetricsProperties(), null);
        ReflectionTestUtils.setField(service, "spanHelper", null);
        ReflectionTestUtils.setField(service, "structLog", null);
    }

    private static KbRagHistoryOutbox row(long id, String payload, String lastError) {
        KbRagHistoryOutbox row = new KbRagHistoryOutbox();
        row.setOutboxId(id);
        row.setHistoryId(id + 100L);
        row.setStatus("DEAD");
        row.setRetryCount(3);
        row.setPayloadJson(payload);
        row.setLastError(lastError);
        row.setCreateTime(LocalDateTime.of(2026, 11, 1, 10, 0, 0));
        return row;
    }

    @Test
    @DisplayName("TC-OX01 开关打开：丢弃前生成 CSV，表头与数据行完整")
    void exportBeforeDiscardWritesCsv() throws IOException {
        KbRagHistoryOutbox old = row(51L, "{\"query\":\"年假\"}", "timeout");
        old.setCreateTime(LocalDateTime.now().minusDays(10));
        when(outboxMapper.selectExpiredDead(any(LocalDateTime.class), eq(50))).thenReturn(List.of(old));
        when(outboxMapper.markDiscarded(anyLong(), anyString(), any(LocalDateTime.class))).thenReturn(1);

        service.autoDiscardExpired();

        List<Path> files;
        try (Stream<Path> stream = Files.list(tempDir)) {
            files = stream.toList();
        }
        assertThat(files).hasSize(1);
        String name = files.get(0).getFileName().toString();
        assertThat(name).startsWith("outbox-dead-backup_").endsWith(".csv");
        String content = Files.readString(files.get(0), StandardCharsets.UTF_8);
        assertThat(content).startsWith("\uFEFF");
        assertThat(content).contains("outbox_id,history_id,payload_json,retry_count,last_error,create_time");
        assertThat(content).contains("51,151");
        assertThat(content).contains("timeout");
        // 导出之后仍然要真的丢弃
        verify(outboxMapper).markDiscarded(eq(51L), anyString(), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("TC-OX02 开关关闭：不产生任何文件，但丢弃照旧")
    void exportIsSkippedWhenDisabled() throws IOException {
        properties.setAutoDiscardExportBefore(false);
        KbRagHistoryOutbox old = row(52L, "{}", null);
        old.setCreateTime(LocalDateTime.now().minusDays(10));
        when(outboxMapper.selectExpiredDead(any(LocalDateTime.class), eq(50))).thenReturn(List.of(old));
        when(outboxMapper.markDiscarded(anyLong(), anyString(), any(LocalDateTime.class))).thenReturn(1);

        service.autoDiscardExpired();

        try (Stream<Path> stream = Files.list(tempDir)) {
            assertThat(stream.toList()).isEmpty();
        }
        verify(outboxMapper).markDiscarded(eq(52L), anyString(), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("TC-OX03 导出失败（目录被普通文件占位）：不阻断丢弃，只记 export_fail 指标")
    void exportFailureDoesNotBlockDiscard() throws IOException {
        Path blocker = tempDir.resolve("blocked");
        Files.writeString(blocker, "not a directory");
        properties.setDeadLetterExportDir(blocker.resolve("sub").toString());
        KbRagHistoryOutbox old = row(53L, "{}", "boom");
        old.setCreateTime(LocalDateTime.now().minusDays(20));
        when(outboxMapper.selectExpiredDead(any(LocalDateTime.class), eq(50))).thenReturn(List.of(old));
        when(outboxMapper.markDiscarded(anyLong(), anyString(), any(LocalDateTime.class))).thenReturn(1);

        service.autoDiscardExpired();

        verify(outboxMapper).markDiscarded(eq(53L), anyString(), any(LocalDateTime.class));
        assertThat(registry.find("app.rag.outbox_export_fail_total").counter()).isNotNull();
        assertThat(registry.find("app.rag.outbox_export_fail_total").counter().count()).isEqualTo(1.0d);
    }

    @Test
    @DisplayName("TC-OX04 转义：payload 含逗号/引号/换行时不破坏列结构")
    void csvCellsAreEscaped() throws IOException {
        KbRagHistoryOutbox tricky = row(54L, "{\"q\":\"a,b\"}\n\"x\"", "err, with comma");
        tricky.setCreateTime(LocalDateTime.now().minusDays(10));
        when(outboxMapper.selectExpiredDead(any(LocalDateTime.class), eq(50))).thenReturn(List.of(tricky));
        when(outboxMapper.markDiscarded(anyLong(), anyString(), any(LocalDateTime.class))).thenReturn(1);

        service.autoDiscardExpired();

        Path file;
        try (Stream<Path> stream = Files.list(tempDir)) {
            file = stream.findFirst().orElseThrow();
        }
        String content = Files.readString(file, StandardCharsets.UTF_8);
        // 引号翻倍 + 整列包裹
        assertThat(content).contains("\"{\"\"q\"\":\"\"a,b\"\"}\n\"\"x\"\"\"");
        assertThat(content).contains("\"err, with comma\"");
    }

    @Test
    @DisplayName("TC-OX05 空批次：不创建目录、不写文件")
    void emptyBatchWritesNothing() throws IOException {
        when(outboxMapper.selectExpiredDead(any(LocalDateTime.class), eq(50))).thenReturn(List.of());

        service.autoDiscardExpired();

        try (Stream<Path> stream = Files.list(tempDir)) {
            assertThat(stream.toList()).isEmpty();
        }
        verify(outboxMapper, never()).markDiscarded(anyLong(), anyString(), any(LocalDateTime.class));
    }
}
