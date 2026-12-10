package com.enterprise.kb.document.service;

import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.common.storage.FileStorage;
import com.enterprise.kb.common.storage.StorageException;
import com.enterprise.kb.common.web.TraceIdFilter;
import com.enterprise.kb.document.chunk.TextChunk;
import com.enterprise.kb.document.chunk.TextChunker;
import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.document.parser.DocumentParser;
import com.enterprise.kb.document.parser.ParsedDocument;
import com.enterprise.kb.document.parser.TextNormalizer;
import com.enterprise.kb.infrastructure.async.AsyncConfig;
import com.enterprise.kb.infrastructure.db.DeadlockRetryExecutor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.List;

/**
 * 文档解析的异步执行者。
 *
 * <p>流程：读取对象 → Tika 抽取文本 → 归一化 → 重叠窗口切片 → 整批落库并置为成功。</p>
 *
 * <p><b>本类不做权限校验</b>：权限在提交任务的 {@link DocumentParseService} 里
 * 已经校验过（异步线程里没有 HTTP 请求上下文，此处再校验反而容易引入
 * "因为上下文丢失而误判无权"的伪故障）。</p>
 *
 * <p><b>异常一律吞掉并落库为 FAILED</b>：异步方法抛出的异常不会有任何人接住，
 * 若直接抛出，任务会"静默消失"而文档永远停在 PARSING。
 * 因此这里把失败原因写进 {@code error_msg}，让前端轮询时能看到明确原因。</p>
 *
 * <p><b>落库事务外包一层死锁重试</b>：{@link DocumentParsePersistence#replaceChunksAndMarkSuccess}
 * 是"删旧切片 + 插新切片 + 改文档状态"的写事务，并发解析时可能被 InnoDB 选为死锁牺牲者
 * 而整体回滚。重试必须发生在事务方法<b>之外</b>才能拿到全新事务，故由
 * {@link DeadlockRetryExecutor} 包裹调用；只重试死锁，其它异常行为完全不变。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DocumentParseWorker {

    /** 未抽取到文本时的用户提示（明确排除 OCR 能力，避免用户以为系统坏了） */
    private static final String EMPTY_TEXT_HINT =
            "未提取到文本内容，该文件可能是扫描件（图片型 PDF）或不含可提取文本，暂不支持 OCR";

    private final KbDocumentMapper documentMapper;
    private final FileStorage fileStorage;
    private final DocumentParser documentParser;
    private final TextChunker textChunker;
    private final DocumentParsePersistence persistence;
    private final DeadlockRetryExecutor deadlockRetry;
    private final DocumentParseRecoveryService recoveryService;

    /**
     * 异步解析文档（旧链路入口，行为与 P2-16 之前完全一致：发出去就不管结果）。
     *
     * <p>【P2-16】实际执行体下沉到 {@link #parseSync(Long)}，本方法只是异步外壳：
     * 这样任务调度器可以在自己的线程里同步调用同一份解析逻辑，
     * 既不复制业务代码，也让"成功 / 失败原因 / 堆栈"变成可回写的结构化结果。</p>
     *
     * @param documentId 文档ID
     */
    @Async(AsyncConfig.DOCUMENT_PARSE_EXECUTOR)
    public void parseAsync(Long documentId) {
        parseSync(documentId);
    }

    /**
     * 同步解析文档（返回结构化结果）。
     *
     * <p><b>执行快照</b>：任务启动时打印一条结构化快照（文档ID/知识库/文件名/大小/摘要/
     * 尝试序号/线程/操作人/traceId）。进程被强杀后，这条快照就是"最后一次解析到哪一步"的
     * 唯一线索——配合看门狗补偿日志可以还原"任务在跑 → 进程消失 → 补偿"的完整过程。</p>
     *
     * <p><b>失败回写</b>：所有异常都通过 {@link DocumentParseRecoveryService#handleFailure}
     * 统一回写（未达上限 → FAILED；达上限 → 死信 DEAD），绝不把异常抛给线程池，
     * 否则任务会"静默消失"而文档永远停在 PARSING。</p>
     *
     * <p><b>返回值语义</b>：{@link ParseOutcome#skipped(String)} 表示"文档已不存在，
     * 没有可做的事"——这不算失败，调度器据此把任务收尾为成功而不是反复重试。</p>
     *
     * @param documentId 文档ID
     * @return 解析结果（成功 / 跳过 / 失败原因与堆栈）
     */
    public ParseOutcome parseSync(Long documentId) {
        long startAt = System.currentTimeMillis();
        Long operatorId = SecurityUtils.getCurrentUserIdOrNull();
        // 这里能打印出 traceId 与操作人，正是 TaskDecorator 生效的直接证据
        log.info("开始解析文档 | documentId={} | traceId={} | operatorId={}",
                documentId, MDC.get(TraceIdFilter.TRACE_ID), operatorId);

        KbDocument document = documentMapper.selectById(documentId);
        if (document == null) {
            // 任务开始前文档已被删除：清掉运行标记，避免看门狗把它当"在跑"而一直跳过
            recoveryService.clearRunningMarker(documentId);
            log.warn("待解析文档已不存在，跳过 | documentId={}", documentId);
            return ParseOutcome.skipped("文档不存在或已删除，任务无需解析");
        }

        logSnapshot(document, operatorId);

        try {
            String normalizedText = readAndNormalize(document);
            List<TextChunk> chunks = textChunker.chunk(normalizedText);
            if (chunks.isEmpty()) {
                throw new BusinessException(ResultCode.DOCUMENT_TEXT_EMPTY, EMPTY_TEXT_HINT);
            }
            // 竞态防护：解析期间文档可能已被删除。这里先读一次删除标记，读到就立即终止——
            // 不再写切片、也不发 REPLACED 事件（事务内还有一道加锁校验兜底，见
            // DocumentParsePersistence#replaceChunksAndMarkSuccess）。
            if (documentMapper.selectById(documentId) == null) {
                log.warn("解析期间文档已被删除，任务提前终止（不写切片、不发向量事件） | documentId={} | 已耗时={}ms",
                        documentId, System.currentTimeMillis() - startAt);
                return ParseOutcome.skipped("解析期间文档已被删除，未写入切片");
            }
            int savedCount = deadlockRetry.execute(
                    "解析落库 documentId=" + documentId,
                    () -> persistence.replaceChunksAndMarkSuccess(document, chunks));
            // 成功：归还重试预算并清运行标记
            recoveryService.handleSuccess(documentId);
            log.info("文档解析成功 | documentId={} | 文本长度={} | 切片数={} | 耗时={}ms",
                    documentId, normalizedText.length(), savedCount, System.currentTimeMillis() - startAt);
            return ParseOutcome.ok();
        } catch (BusinessException ex) {
            // 可预期的失败（无文本、配置问题等）：只记 warn，不打印堆栈
            recoveryService.handleFailure(documentId, ex.getMessage());
            return ParseOutcome.failure(ex.getMessage(), null);
        } catch (Exception ex) {
            if (DeadlockRetryExecutor.isDeadlock(ex)) {
                // 死锁图已由 DeadlockRetryExecutor 在放弃重试时打印，这里只补业务侧上下文，
                // 避免同一张图在日志里重复刷两遍
                log.error("文档解析因数据库死锁失败（重试补偿已耗尽） | documentId={} | 耗时={}ms | "
                                + "处理建议：按上方死锁图定位锁循环",
                        documentId, System.currentTimeMillis() - startAt);
            }
            recoveryService.handleFailure(documentId, "解析异常：" + rootCauseMessage(ex));
            log.error("文档解析发生未预期异常 | documentId={} | 耗时={}ms",
                    documentId, System.currentTimeMillis() - startAt, ex);
            return ParseOutcome.failure("解析异常：" + rootCauseMessage(ex), stackTrace(ex));
        } catch (Throwable error) {
            // Error（OOM、StackOverflow 等）同样必须回写状态，否则文档会永久卡在解析中；
            // 回写后重新抛出，交给线程池的异常处理器记录（不吞掉致命错误）
            recoveryService.handleFailure(documentId, "解析发生致命错误：" + rootCauseMessage(error));
            log.error("文档解析发生致命错误 | documentId={} | 耗时={}ms",
                    documentId, System.currentTimeMillis() - startAt, error);
            throw error;
        } finally {
            // 兜底：无论成功/失败/致命错误，运行标记都必须清掉，
            // 否则看门狗会把这篇文档一直当成"在跑"而跳过补偿
            recoveryService.clearRunningMarker(documentId);
        }
    }

    /**
     * 【P2-16】异常堆栈字符串（写入任务表的 {@code error_stack}，供后台详情弹窗展示）。
     *
     * @param ex 异常
     * @return 堆栈文本
     */
    private String stackTrace(Throwable ex) {
        StringWriter writer = new StringWriter();
        ex.printStackTrace(new PrintWriter(writer));
        return writer.toString();
    }

    /**
     * 打印任务执行快照（崩溃后用于还原"最后一次解析状态"）。
     *
     * @param document   文档实体
     * @param operatorId 操作人ID（异步线程里已脱离请求上下文，可能为 null）
     */
    private void logSnapshot(KbDocument document, Long operatorId) {
        log.info("解析执行快照 | documentId={} | kbId={} | fileName={} | fileSize={} | fileMd5={} | "
                        + "status={} | chunkCount={} | uploaderId={} | operatorId={} | thread={} | startAt={}",
                document.getId(), document.getKbId(), document.getFileName(), document.getFileSize(),
                document.getFileMd5(), document.getStatus(), document.getChunkCount(),
                document.getUploaderId(), operatorId, Thread.currentThread().getName(),
                System.currentTimeMillis());
    }

    /**
     * 从对象存储读回文档并抽取、归一化文本。
     *
     * @param document 文档实体
     * @return 归一化后的全文
     */
    private String readAndNormalize(KbDocument document) {
        ParsedDocument parsed;
        // 流必须关闭，否则会泄漏底层 HTTP 连接
        try (InputStream inputStream = fileStorage.getObject(document.getObjectKey())) {
            parsed = documentParser.parse(inputStream, document.getFileName());
        } catch (IOException ex) {
            throw new StorageException("关闭文档流失败：" + document.getObjectKey(), ex);
        }

        if (parsed.isTextBlank()) {
            throw new BusinessException(ResultCode.DOCUMENT_TEXT_EMPTY, EMPTY_TEXT_HINT);
        }
        String normalized = TextNormalizer.normalize(parsed.text());
        if (normalized.isBlank()) {
            throw new BusinessException(ResultCode.DOCUMENT_TEXT_EMPTY, EMPTY_TEXT_HINT);
        }
        return normalized;
    }

    /**
     * 取异常链最底层的原因信息，避免只看到一层无信息量的包装异常。
     *
     * @param ex 异常
     * @return 原因描述
     */
    private String rootCauseMessage(Throwable ex) {
        Throwable cause = ex;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        String message = cause.getMessage();
        return (message == null || message.isBlank()) ? cause.getClass().getSimpleName() : message;
    }
}
