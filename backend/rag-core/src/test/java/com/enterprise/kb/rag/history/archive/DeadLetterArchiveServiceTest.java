package com.enterprise.kb.rag.history.archive;

import com.enterprise.kb.common.metrics.MetricsProperties;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.rag.entity.KbRagHistoryOutbox;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P4-07】死信 CSV 归档底座：本地成功、MinIO 缺失降级、彻底失败只埋点。
 *
 * <p>三条断言背后是同一个线上约束：<b>归档是旁路，任何一档失败都不允许影响死信丢弃</b>。
 * 因此 {@code archiveAsync} 永不抛异常，失败只体现在统计与指标上。</p>
 *
 * <p>为什么用真实线程池而不是同步 mock：归档是异步提交的，{@code archiveAsync} 返回时任务
 * 可能还没跑完；这里用轮询等待统计变化，避免用 sleep 固定时长导致抖动。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
class DeadLetterArchiveServiceTest {

    @TempDir
    Path tempDir;

    private OutboxArchiveProperties properties;
    private SimpleMeterRegistry registry;

    @BeforeEach
    void setUp() {
        properties = new OutboxArchiveProperties();
        registry = new SimpleMeterRegistry();
        new MetricsRegistry(registry, new MetricsProperties(), null);
    }

    private Path csv() throws IOException {
        Path file = tempDir.resolve("outbox-dead-backup_20261119_130000.csv");
        Files.writeString(file, "\uFEFFoutbox_id,history_id\n1,2\n", StandardCharsets.UTF_8);
        return file;
    }

    private static KbRagHistoryOutbox row(long id) {
        KbRagHistoryOutbox row = new KbRagHistoryOutbox();
        row.setOutboxId(id);
        row.setHistoryId(id + 100L);
        row.setStatus("DEAD");
        row.setPayloadJson("{\"historyId\":" + (id + 100L) + "}");
        return row;
    }

    /** 等待统计里的某个计数到达期望值（异步执行，不能立即断言）。 */
    private static void awaitCount(DeadLetterArchiveService service, String key, long expected, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            Object got = service.stats().get(key);
            if (got instanceof Long value && value >= expected) {
                return;
            }
            try {
                Thread.sleep(20L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    @Test
    @DisplayName("TC-AR01 local 模式：CSV 存在即归档成功，统计与指标为 success")
    void localModeArchivesSuccessfully() throws IOException {
        DeadLetterArchiveService service = new DeadLetterArchiveService(properties,
                List.of(new LocalFileArchiveSender()));
        service.init();
        try {
            Path file = csv();
            service.archiveAsync(file, List.of(row(1L)));
            awaitCount(service, "success", 1L, 3000L);

            Map<String, Object> stats = service.stats();
            assertThat(stats).containsEntry("archiveMode", "local");
            assertThat(stats.get("success")).isEqualTo(1L);
            assertThat(stats.get("fail")).isEqualTo(0L);
            assertThat((String) stats.get("lastLocation")).contains("outbox-dead-backup_");
            assertThat(registry.find("app.rag.dead_archive_total")
                    .tag("type", "local").tag("outcome", "success").counter().count())
                    .isEqualTo(1.0d);
        } finally {
            service.shutdown();
        }
    }

    @Test
    @DisplayName("TC-AR02 请求 minio 但没有 minio 实现：降级到 local 并计 degraded")
    void missingMinioSenderDegradesToLocal() throws IOException {
        properties.setArchiveMode(OutboxArchiveProperties.MODE_MINIO);
        // 故意只提供 local 实现：模拟"配置写了 minio，但环境里没装好对象存储"
        DeadLetterArchiveService service = new DeadLetterArchiveService(properties,
                List.of(new LocalFileArchiveSender()));
        service.init();
        try {
            service.archiveAsync(csv(), List.of(row(2L)));
            awaitCount(service, "degraded", 1L, 3000L);

            Map<String, Object> stats = service.stats();
            assertThat(stats).containsEntry("archiveMode", "minio");
            assertThat(stats.get("degraded")).isEqualTo(1L);
            // 降级不等于失败：本地副本已确认，因此 fail 仍为 0
            assertThat(stats.get("fail")).isEqualTo(0L);
            assertThat(registry.find("app.rag.dead_archive_total")
                    .tag("type", "minio").tag("outcome", "degraded").counter().count())
                    .isEqualTo(1.0d);
        } finally {
            service.shutdown();
        }
    }

    @Test
    @DisplayName("TC-AR03 local 模式彻底失败：不抛异常，只记 fail 与 archive_fail 指标")
    void localFailureOnlyCountsMetric() {
        Path missing = tempDir.resolve("not-exists.csv");
        DeadLetterArchiveService service = new DeadLetterArchiveService(properties,
                List.of(new LocalFileArchiveSender()));
        service.init();
        try {
            service.archiveAsync(missing, List.of(row(3L)));
            awaitCount(service, "fail", 1L, 3000L);

            assertThat(service.stats().get("fail")).isEqualTo(1L);
            assertThat(registry.find("app.rag.dead_archive_fail_total")
                    .tag("type", "local").counter().count()).isEqualTo(1.0d);
        } finally {
            service.shutdown();
        }
    }

    @Test
    @DisplayName("TC-AR04 MinIO 投递抛异常且本地也缺失：fail 计数，仍不抛出")
    void minioFailureWithNoLocalCopyCountsFail() {
        properties.setArchiveMode(OutboxArchiveProperties.MODE_MINIO);
        DeadLetterArchiveSender brokenMinio = new DeadLetterArchiveSender() {
            @Override
            public String mode() {
                return OutboxArchiveProperties.MODE_MINIO;
            }

            @Override
            public ArchiveResult archive(Path csv, List<KbRagHistoryOutbox> rows) {
                throw new IllegalStateException("connect timed out: rag-dev-minio:9000");
            }
        };
        DeadLetterArchiveService service = new DeadLetterArchiveService(properties,
                List.of(brokenMinio));
        service.init();
        try {
            service.archiveAsync(tempDir.resolve("missing.csv"), List.of(row(4L)));
            awaitCount(service, "fail", 1L, 3000L);

            assertThat(service.stats().get("fail")).isEqualTo(1L);
            assertThat(registry.find("app.rag.dead_archive_fail_total")
                    .tag("type", "minio").counter().count()).isEqualTo(1.0d);
        } finally {
            service.shutdown();
        }
    }

    @Test
    @DisplayName("TC-AR05 空参数/null CSV 直接返回，不建任务也不抛")
    void nullInputsAreTolerated() {
        DeadLetterArchiveService service = new DeadLetterArchiveService(properties,
                List.of(new LocalFileArchiveSender()));
        service.init();
        try {
            service.archiveAsync(null, List.of(row(5L)));
            service.archiveAsync(csvQuietly(), null);
            assertThat(service.stats().get("success")).isEqualTo(0L);
            assertThat(service.stats().get("fail")).isEqualTo(0L);
        } finally {
            service.shutdown();
        }
    }

    private Path csvQuietly() {
        try {
            return csv();
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    @Test
    @DisplayName("TC-AR06 本地文件缺失时 LocalFileArchiveSender 直接报错（由服务层降级处理）")
    void localSenderThrowsWhenFileMissing() {
        LocalFileArchiveSender sender = new LocalFileArchiveSender();
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> sender.archive(tempDir.resolve("nope.csv"), List.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("归档文件不存在");
    }
}
