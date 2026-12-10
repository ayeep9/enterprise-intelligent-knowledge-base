package com.enterprise.kb.document.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.document.config.DocumentParseRecoveryProperties;
import com.enterprise.kb.document.dto.ChunkResponse;
import com.enterprise.kb.document.dto.ParseStatusResponse;
import com.enterprise.kb.document.entity.KbChunk;
import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.mapper.KbChunkMapper;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.knowledgebase.service.KbMembershipService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.concurrent.RejectedExecutionException;

/**
 * 文档解析编排服务（对外入口）。
 *
 * <p>职责：权限校验 → 原子占位 → 提交异步任务；以及解析状态与切片的查询。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DocumentParseService {

    private final KbDocumentMapper documentMapper;
    private final KbChunkMapper chunkMapper;
    private final KbMembershipService kbMembershipService;
    private final DocumentParsePersistence persistence;
    private final DocumentParseWorker parseWorker;
    private final DocumentParseRecoveryService recoveryService;
    private final DocumentParseRecoveryProperties recoveryProperties;

    /**
     * 触发文档解析。
     *
     * <p>同一个接口同时承担「首次解析」与「失败后重试」：无论文档当前是
     * 待解析、解析成功还是解析失败，都允许重新触发（重新解析会整批替换切片）。
     * 唯一被拒绝的情况是「正在解析中」（30011）。</p>
     *
     * @param documentId 文档ID
     */
    public void triggerParse(Long documentId) {
        Long userId = SecurityUtils.getCurrentUserId();
        KbDocument document = documentMapper.selectById(documentId);
        if (document == null) {
            throw new BusinessException(ResultCode.DOCUMENT_NOT_FOUND);
        }
        // 解析会改动文档状态与切片数据，因此要求知识库写权限
        if (!kbMembershipService.canWrite(userId, document.getKbId())) {
            log.warn("触发解析被拒：无知识库写权限 | userId={} | kbId={}", userId, document.getKbId());
            throw new BusinessException(ResultCode.KB_ACCESS_DENIED);
        }

        // 原子占位失败说明已有解析任务在跑
        if (persistence.claimForParsing(documentId) == 0) {
            throw new BusinessException(ResultCode.DOCUMENT_PARSING);
        }

        // 认领成功即开始计数并写运行标记：看门狗据此不误杀在途任务，重试预算据此判定死信
        recoveryService.beginAttempt(documentId);

        try {
            parseWorker.parseAsync(documentId);
            log.info("解析任务已提交 | documentId={} | kbId={} | operatorId={}",
                    documentId, document.getKbId(), userId);
        } catch (RejectedExecutionException ex) {
            // 队列已满：必须把占位回滚掉，否则文档会永远卡在"解析中"再也无法重试
            recoveryService.handleFailure(documentId, ResultCode.DOCUMENT_PARSE_QUEUE_FULL.getMessage());
            log.warn("解析任务被线程池拒绝（队列已满） | documentId={}", documentId);
            throw new BusinessException(ResultCode.DOCUMENT_PARSE_QUEUE_FULL);
        }
    }

    /**
     * 【P2-16】同步执行一次文档解析（供解析任务调度器调用）。
     *
     * <p>与 {@link #triggerParse(Long)} 共用同一套"认领占位 → 重试计数 → 解析"编排，
     * 区别只有两点：<b>同步执行</b>（调度器要据此感知成败与耗时、实现超时控制）、
     * <b>不做权限校验</b>（调度线程没有 HTTP 上下文；数据权限在"上传/触发"那一刻已经校验过，
     * 与 {@link DocumentParseWorker} 的既有取舍一致）。</p>
     *
     * <p><b>为什么不复制解析代码</b>：真正的解析（读对象存储 → Tika → 归一化 → 切片 → 落库）
     * 仍然只在 {@link DocumentParseWorker} 里有一份，本方法只负责编排，
     * 避免出现"人工触发"与"任务调度"两套行为不一致的解析实现。</p>
     *
     * @param documentId 文档ID
     * @return 解析结果（成功 / 跳过 / 失败原因与堆栈）
     * @throws BusinessException 文档不存在（30003）或文档正在被其它入口解析（30011）
     */
    public ParseOutcome parseInline(Long documentId) {
        KbDocument document = documentMapper.selectById(documentId);
        if (document == null) {
            throw new BusinessException(ResultCode.DOCUMENT_NOT_FOUND);
        }
        // 原子占位失败说明已有解析任务在跑（例如用户刚从页面手动触发了同一条解析）
        if (persistence.claimForParsing(documentId) == 0) {
            throw new BusinessException(ResultCode.DOCUMENT_PARSING);
        }
        // 认领成功即开始计数并写运行标记：看门狗据此不误杀在途任务，重试预算据此判定死信
        recoveryService.beginAttempt(documentId);
        log.info("解析任务调度器同步执行解析 | documentId={} | kbId={}", documentId, document.getKbId());
        return parseWorker.parseSync(documentId);
    }

    /**
     * 人工重置解析状态（供前端「重置重试」使用）。
     *
     * <p>为什么不直接复用 {@code POST /{id}/parse}：死信状态的文档需要先
     * <b>归还重试预算</b>（清空尝试计数）并清掉失败原因，否则下一次失败会立即
     * 再次进入死信；另外"正在解析中"的文档需要显式 {@code force} 才允许重置，
     * 避免误伤在途任务。</p>
     *
     * @param documentId 文档ID
     * @param force      是否强制重置（true 表示连"仍在解析中"的文档也重置）
     */
    public void resetParse(Long documentId, boolean force) {
        Long userId = SecurityUtils.getCurrentUserId();
        KbDocument document = documentMapper.selectById(documentId);
        if (document == null) {
            throw new BusinessException(ResultCode.DOCUMENT_NOT_FOUND);
        }
        // 与触发解析保持同一套权限口径：重置会改动文档状态，因此要求知识库写权限
        if (!kbMembershipService.canWrite(userId, document.getKbId())) {
            log.warn("重置解析状态被拒：无知识库写权限 | userId={} | kbId={}", userId, document.getKbId());
            throw new BusinessException(ResultCode.KB_ACCESS_DENIED);
        }

        // 边界校验：仍在解析中且未显式 force 时拒绝，避免误伤在途任务
        if (!force && isParsingInProgress(document)) {
            log.warn("重置解析状态被拒：文档仍在解析中 | documentId={} | updateTime={}",
                    documentId, document.getUpdateTime());
            throw new BusinessException(ResultCode.DOCUMENT_PARSING);
        }

        persistence.resetToPending(documentId);
        recoveryService.resetRuntimeState(documentId);
        log.info("重置解析状态成功 | documentId={} | kbId={} | operatorId={} | force={} | 原状态={}",
                documentId, document.getKbId(), userId, force, document.getStatus());
    }

    /**
     * 判断文档是否"确实在解析中"（用于重置接口的边界校验）。
     *
     * <p>判定口径与看门狗保持一致：状态为解析中，且<b>没有</b>超过卡死阈值。
     * 超过阈值的解析中文档属于崩溃遗留的孤儿，允许被重置（这正是恢复入口的价值）。</p>
     *
     * @param document 文档
     * @return true 表示正在正常解析中，不应被重置
     */
    private boolean isParsingInProgress(KbDocument document) {
        if (document.getStatus() == null || document.getStatus() != KbDocument.STATUS_PARSING) {
            return false;
        }
        LocalDateTime deadline = LocalDateTime.now()
                .minusMinutes(Math.max(1, recoveryProperties.getStuckTimeoutMinutes()));
        return document.getUpdateTime() == null || !document.getUpdateTime().isBefore(deadline);
    }

    /**
     * 查询文档解析状态。
     *
     * @param documentId 文档ID
     * @return 解析状态
     */
    public ParseStatusResponse getParseStatus(Long documentId) {
        Long userId = SecurityUtils.getCurrentUserId();
        KbDocument document = requireReadableDocument(userId, documentId);
        return ParseStatusResponse.of(document);
    }

    /**
     * 分页查询文档切片。
     *
     * @param documentId 文档ID
     * @param current    页码，从 1 开始
     * @param size       每页条数
     * @return 分页结果
     */
    public PageResult<ChunkResponse> pageChunks(Long documentId, long current, long size) {
        Long userId = SecurityUtils.getCurrentUserId();
        KbDocument document = requireReadableDocument(userId, documentId);

        Page<KbChunk> page = chunkMapper.selectPage(new Page<>(current, size),
                Wrappers.<KbChunk>lambdaQuery()
                        .eq(KbChunk::getDocId, document.getId())
                        .orderByAsc(KbChunk::getChunkIndex));
        return PageResult.of(page, ChunkResponse::of);
    }

    /**
     * 取文档并校验当前用户的读权限。
     *
     * @param userId     用户ID
     * @param documentId 文档ID
     * @return 文档实体
     */
    private KbDocument requireReadableDocument(Long userId, Long documentId) {
        KbDocument document = documentMapper.selectById(documentId);
        if (document == null) {
            throw new BusinessException(ResultCode.DOCUMENT_NOT_FOUND);
        }
        if (!kbMembershipService.canRead(userId, document.getKbId())) {
            log.warn("访问解析结果被拒：无知识库读权限 | userId={} | kbId={}", userId, document.getKbId());
            throw new BusinessException(ResultCode.KB_ACCESS_DENIED);
        }
        return document;
    }
}
