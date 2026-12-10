package com.enterprise.kb.document.service;

import com.enterprise.kb.common.storage.FileStorage;
import com.enterprise.kb.document.chunk.TextChunk;
import com.enterprise.kb.document.chunk.TextChunker;
import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.document.parser.DocumentParser;
import com.enterprise.kb.document.parser.ParsedDocument;
import com.enterprise.kb.infrastructure.db.BatchWriteException;
import com.enterprise.kb.infrastructure.db.DeadlockRetryExecutor;
import com.enterprise.kb.infrastructure.db.DeadlockRetryProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DeadlockLoserDataAccessException;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 解析异步执行者的单元测试（R-33：批量写入与 R-22 重试的衔接）。
 *
 * <p>回答一个关键问题：<b>改成批量 UPSERT 之后，写入失败还会不会走原来的死锁重试链路？</b>
 * 这里用真实的 {@link DeadlockRetryExecutor} + 被打桩的持久层来验证：</p>
 * <ul>
 *     <li>第一次批量写入抛死锁 → 重试后成功 → 文档落成"解析成功"，不写失败标记</li>
 *     <li>始终死锁 → 按配置次数重试后放弃 → 落成"解析失败"，错误信息仍是原来的格式</li>
 *     <li>非死锁的批量写入失败 → 不重试，直接落成"解析失败"（不放大故障）</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class DocumentParseWorkerTest {

    private static final long DOCUMENT_ID = 1001L;
    private static final long KB_ID = 2001L;

    private KbDocumentMapper documentMapper;
    private FileStorage fileStorage;
    private DocumentParser documentParser;
    private TextChunker textChunker;
    private DocumentParsePersistence persistence;
    private DocumentParseRecoveryService recoveryService;
    private DocumentParseWorker worker;

    @BeforeEach
    void setUp() throws Exception {
        documentMapper = mock(KbDocumentMapper.class);
        fileStorage = mock(FileStorage.class);
        documentParser = mock(DocumentParser.class);
        textChunker = mock(TextChunker.class);
        persistence = mock(DocumentParsePersistence.class);
        recoveryService = mock(DocumentParseRecoveryService.class);

        // 退避配成 0，让用例只验证"重试逻辑"而不被真实等待拖慢
        DeadlockRetryProperties retryProperties = new DeadlockRetryProperties();
        retryProperties.setMaxAttempts(3);
        retryProperties.setInitialBackoffMs(0L);
        retryProperties.setMaxBackoffMs(0L);
        retryProperties.setReportInnoDbStatus(false);

        worker = new DocumentParseWorker(documentMapper, fileStorage, documentParser, textChunker,
                persistence, new DeadlockRetryExecutor(retryProperties, null), recoveryService);

        KbDocument document = new KbDocument();
        document.setId(DOCUMENT_ID);
        document.setKbId(KB_ID);
        document.setObjectKey("kb/2001/doc.txt");
        document.setFileName("doc.txt");
        when(documentMapper.selectById(DOCUMENT_ID)).thenReturn(document);

        InputStream stream = new ByteArrayInputStream("测试正文".getBytes(StandardCharsets.UTF_8));
        when(fileStorage.getObject(anyString())).thenReturn(stream);
        when(documentParser.parse(any(InputStream.class), anyString()))
                .thenReturn(new ParsedDocument("年假需提前三个工作日申请，病假需提供医院证明。", "text/plain", "doc"));
        when(textChunker.chunk(anyString())).thenReturn(List.of(
                new TextChunk(0, "年假需提前三个工作日申请", 0, 11, 8),
                new TextChunk(1, "病假需提供医院证明", 9, 18, 8)));
    }

    @Test
    @DisplayName("批量写入首次死锁：重试后成功，文档落成解析成功且不写失败标记")
    void shouldRetryBatchWriteDeadlockAndSucceed() {
        when(persistence.replaceChunksAndMarkSuccess(any(KbDocument.class), any()))
                .thenThrow(deadlock())
                .thenReturn(2);

        worker.parseAsync(DOCUMENT_ID);

        verify(persistence, times(2)).replaceChunksAndMarkSuccess(any(KbDocument.class), any());
        verify(recoveryService, never()).handleFailure(anyLong(), anyString());
    }

    @Test
    @DisplayName("批量写入持续死锁：按配置次数重试后落成解析失败，错误信息格式不变")
    void shouldMarkFailedAfterRetriesExhausted() {
        when(persistence.replaceChunksAndMarkSuccess(any(KbDocument.class), any()))
                .thenThrow(deadlock());

        worker.parseAsync(DOCUMENT_ID);

        // maxAttempts=3 → 一共尝试 3 次
        verify(persistence, times(3)).replaceChunksAndMarkSuccess(any(KbDocument.class), any());

        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(recoveryService).handleFailure(eq(DOCUMENT_ID), message.capture());
        assertThat(message.getValue())
                .as("错误信息仍是原有的「解析异常：」前缀 + 最底层原因，用户可见文案不变")
                .startsWith("解析异常：")
                .contains("Deadlock found when trying to get lock");
    }

    @Test
    @DisplayName("非死锁的批量写入失败：不重试，直接落成解析失败")
    void shouldNotRetryNonDeadlockBatchFailure() {
        when(persistence.replaceChunksAndMarkSuccess(any(KbDocument.class), any()))
                .thenThrow(new BatchWriteException("批量写入失败 | 操作=解析落库切片 | 失败批次=1/1",
                        new SQLException("Data too long for column 'content'", "22001", 1406)));

        worker.parseAsync(DOCUMENT_ID);

        verify(persistence, times(1)).replaceChunksAndMarkSuccess(any(KbDocument.class), any());
        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(recoveryService).handleFailure(eq(DOCUMENT_ID), message.capture());
        assertThat(message.getValue()).contains("Data too long for column 'content'");
    }

    /** 构造 Spring 对 MySQL 1213 的翻译异常（与真实链路一致） */
    private static DeadlockLoserDataAccessException deadlock() {
        return new DeadlockLoserDataAccessException("Deadlock found when trying to get lock; try restarting transaction",
                new SQLException("Deadlock found when trying to get lock; try restarting transaction", "40001", 1213));
    }
}
