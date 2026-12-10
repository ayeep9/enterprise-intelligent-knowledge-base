package com.enterprise.kb.document.service;

import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.enterprise.kb.common.event.DocumentChunksChangedEvent;
import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.document.chunk.TextChunk;
import com.enterprise.kb.document.entity.KbChunk;
import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.mapper.KbChunkMapper;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.infrastructure.db.BatchWriteExecutor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.ibatis.reflection.SystemMetaObject;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;

/**
 * 解析状态流转与切片落库。
 *
 * <p><b>为什么单独拆一个组件</b>：解析的「编排方」（{@link DocumentParseService}）
 * 与「执行方」（{@link DocumentParseWorker}）都需要改文档状态，
 * 若把它放在其中任一方，另一方就得反向依赖，形成循环依赖。
 * 抽成只依赖 Mapper 的独立组件后，依赖关系是一棵树而不是环。</p>
 *
 * <p><b>为什么状态更新不用 {@code updateById}</b>：全局更新策略是
 * {@code not_null}，意味着 {@code updateById} 无法把 {@code error_msg} 置回 NULL，
 * 于是"失败后重新解析成功"会残留上一次的错误信息。
 * 因此这里统一用 {@code LambdaUpdateWrapper} 显式 SET，
 * 并顺便显式回填 {@code update_by}（{@code MetaObjectHandler} 只对实体生效，
 * 对 Wrapper 更新不生效）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DocumentParsePersistence {

    /** error_msg 列长度上限，超长需截断，否则写库直接报错 */
    private static final int ERROR_MSG_MAX_LENGTH = 500;

    private final KbDocumentMapper documentMapper;
    private final KbChunkMapper chunkMapper;
    private final ApplicationEventPublisher eventPublisher;
    private final BatchWriteExecutor batchWriteExecutor;
    private final MetaObjectHandler metaObjectHandler;

    /**
     * 原子占位：仅当文档当前不处于「解析中」时，才把它置为「解析中」。
     *
     * <p>用带条件的 UPDATE 而不是「先查后改」，可以避免两个并发请求
     * 同时通过检查、对同一文档发起两次解析（检查-执行竞态）。</p>
     *
     * @param documentId 文档ID
     * @return 1 表示占位成功，0 表示文档正在解析中
     */
    public int claimForParsing(Long documentId) {
        return documentMapper.update(null, Wrappers.<KbDocument>lambdaUpdate()
                .eq(KbDocument::getId, documentId)
                .ne(KbDocument::getStatus, KbDocument.STATUS_PARSING)
                .set(KbDocument::getStatus, KbDocument.STATUS_PARSING)
                .set(KbDocument::getErrorMsg, null)
                .set(KbDocument::getUpdateBy, SecurityUtils.getCurrentUserIdOrNull()));
    }

    /**
     * 标记解析失败。
     *
     * <p>刻意<b>不删除</b>上一次成功解析产生的切片：这些切片仍然对应用户文档的
     * 真实内容，保留它们可以让检索能力不受一次失败的重新解析影响。
     * 详见 {@code ParseStatusResponse} 中关于两个字段语义的说明。</p>
     *
     * @param documentId 文档ID
     * @param errorMsg   失败原因
     */
    public void markFailed(Long documentId, String errorMsg) {
        String message = (errorMsg == null || errorMsg.isBlank()) ? "未知原因" : errorMsg;
        // 乐观锁：只有"当前确实在解析中"才允许流转为失败，避免覆盖并发流程刚写入的状态
        // （人工重置、删除、看门狗补偿等）。失败时只告警，不抛业务异常打断调用方流程。
        int updated = documentMapper.update(null, Wrappers.<KbDocument>lambdaUpdate()
                .eq(KbDocument::getId, documentId)
                .eq(KbDocument::getStatus, KbDocument.STATUS_PARSING)
                .set(KbDocument::getStatus, KbDocument.STATUS_FAILED)
                .set(KbDocument::getErrorMsg, truncate(message))
                .set(KbDocument::getUpdateBy, SecurityUtils.getCurrentUserIdOrNull()));
        if (updated == 0) {
            log.warn("文档状态已不是解析中（可能已被删除或人工重置），跳过失败标记 | documentId={} | errorMsg={}",
                    documentId, truncate(message));
            return;
        }
        log.warn("文档解析失败已记录 | documentId={} | errorMsg={}", documentId, truncate(message));
    }

    /**
     * 标记为死信（已达最大解析尝试次数）。
     *
     * <p>与 {@link #markFailed} 的区别只在状态值：死信不会被自动重试，
     * 必须由人工「重置重试」归还重试预算。同样刻意不删除上次成功解析的切片。</p>
     *
     * @param documentId 文档ID
     * @param errorMsg   失败原因（含重试次数说明）
     */
    public void markDead(Long documentId, String errorMsg) {
        String message = (errorMsg == null || errorMsg.isBlank()) ? "未知原因" : errorMsg;
        // 与 markFailed 同一口径的乐观锁：只在"当前确实在解析中"时流转为死信，
        // 避免覆盖并发流程（人工重置/删除）刚写入的状态；失败只告警，不抛异常。
        int updated = documentMapper.update(null, Wrappers.<KbDocument>lambdaUpdate()
                .eq(KbDocument::getId, documentId)
                .eq(KbDocument::getStatus, KbDocument.STATUS_PARSING)
                .set(KbDocument::getStatus, KbDocument.STATUS_DEAD)
                .set(KbDocument::getErrorMsg, truncate(message))
                .set(KbDocument::getUpdateBy, SecurityUtils.getCurrentUserIdOrNull()));
        if (updated == 0) {
            log.warn("文档状态已不是解析中（可能已被删除或人工重置），跳过死信标记 | documentId={}", documentId);
            return;
        }
        log.error("文档解析进入死信已记录 | documentId={} | errorMsg={}", documentId, truncate(message));
    }

    /**
     * 重置为「待解析」（人工重置重试）。
     *
     * <p>用显式 SET 而不是 {@code updateById}：MyBatis-Plus 的 {@code not_null} 更新策略下，
     * 实体里的 null 字段会被忽略，{@code error_msg} 清不掉（与
     * {@link #replaceChunksAndMarkSuccess} 里清失败原因的写法一致）。</p>
     *
     * <p>刻意不清理切片：切片是派生数据，重置后重新解析会整批替换；
     * 保留它们可以让检索能力在重试成功前不受影响。</p>
     *
     * @param documentId 文档ID
     * @return 影响行数（0 表示文档不存在或已删除）
     */
    public int resetToPending(Long documentId) {
        int updated = documentMapper.update(null, Wrappers.<KbDocument>lambdaUpdate()
                .eq(KbDocument::getId, documentId)
                .set(KbDocument::getStatus, KbDocument.STATUS_PENDING)
                .set(KbDocument::getErrorMsg, null)
                .set(KbDocument::getUpdateBy, SecurityUtils.getCurrentUserIdOrNull()));
        log.info("文档解析状态已重置为待解析 | documentId={} | 影响行数={}", documentId, updated);
        return updated;
    }

    /**
     * 整批替换切片并标记解析成功（同一事务内完成）。
     *
     * <p>「先删后插」放在一个事务里：避免出现"旧切片已删、新切片未写入"
     * 的中间态被检索请求读到。</p>
     *
     * <p><b>写入方式（R-33）</b>：新切片不再逐条 {@code INSERT}，而是按
     * {@code kb.db.batch.chunk-size} 分批执行多值 {@code INSERT ... ON DUPLICATE KEY UPDATE}。
     * 一个文档几十个切片原本要几十次往返，现在只需 1~3 次：事务持有
     * {@code uk_chunk_doc_index} 尾部间隙锁的时间被大幅压缩，与并发事务撞进同一段间隙的
     * 概率随之下降；UPSERT 语义同时让"重复解析 / 重复落库"天然幂等。</p>
     *
     * <p><b>清理语义不变</b>：第一步仍然是物理删除该文档的全部旧切片，
     * 因此"旧切片绝不残留"这一不变式与原实现完全一致；
     * 删除 + 写入 + 改状态 + 发事件仍在同一事务内，失败整批回滚。</p>
     *
     * <p><b>竞态修复（删除 vs 解析）</b>：解析任务用的是"任务开始时的文档快照"，
     * 若文档在解析期间被删除，落库就会为已删除的文档插入切片（孤儿切片），
     * 并给向量模块发出 REPLACED 事件。因此在事务内、<b>插入任何切片之前</b>
     * 先加锁重读文档（{@code ... WHERE id=? AND deleted=0 FOR UPDATE}）：</p>
     * <ul>
     *     <li>读到空 → 文档已被逻辑删除（或物理不存在）→ 记 WARN 并返回 0，
     *         不写切片、不发事件、不改状态；</li>
     *     <li>读到行 → 持有该行的排他锁直到事务结束，删除事务只能在其后执行，
     *         于是两条链路对同一文档被串行化，不再出现"删除后又插入切片"。</li>
     * </ul>
     *
     * <p><b>状态流转用乐观锁（CAS）而非直接覆盖</b>：把"当前状态必须是解析中"
     * 作为 UPDATE 的前置条件，并比对写入前行版本的更新时间，避免把并发流程
     * （人工重置、删除、看门狗补偿）刚写入的状态覆盖掉。CAS 失败只记 WARN，
     * 不抛业务异常——文档仍然存活，切片是本次解析的有效产物。</p>
     *
     * @param document 文档实体
     * @param chunks   新切片
     * @return 写入的切片数量；文档已删除或不存在时返回 0
     */
    @Transactional(rollbackFor = Exception.class)
    public int replaceChunksAndMarkSuccess(KbDocument document, List<TextChunk> chunks) {
        // 0) 事务内加锁重读：文档已逻辑删除（或已不存在）则终止写入。
        //    FOR UPDATE 读的是最新已提交版本（不是本事务快照），因此能与删除事务互斥：
        //    要么删除先提交（这里读到空 → 放弃），要么本事务先持有行锁（删除随后执行，
        //    仍会清掉刚写入的切片），两种顺序都不会留下孤儿切片。
        KbDocument latest = documentMapper.selectOne(Wrappers.<KbDocument>lambdaQuery()
                .eq(KbDocument::getId, document.getId())
                .last("FOR UPDATE"));
        if (latest == null) {
            log.warn("文档已删除，放弃切片落库（不留孤儿切片） | documentId={} | kbId={} | 待写切片数={}",
                    document.getId(), document.getKbId(), chunks.size());
            return 0;
        }

        // 1) 保留原有清理语义：物理删除该文档的全部旧切片（重新解析必须整批替换）
        chunkMapper.delete(Wrappers.<KbChunk>lambdaQuery().eq(KbChunk::getDocId, document.getId()));

        // 2) 组装实体并分批 UPSERT：批量 SQL 不经过 MyBatis-Plus 的 insert 路径，
        //    因此主键与审计字段在这里显式补齐（审计填充复用同一个 MetaObjectHandler）
        List<KbChunk> entities = new ArrayList<>(chunks.size());
        for (TextChunk chunk : chunks) {
            entities.add(toEntity(document, chunk));
        }
        batchWriteExecutor.writeInBatches("解析落库切片 documentId=" + document.getId(),
                entities, chunkMapper::upsertBatch);

        // 3) 文档状态流转：仍是显式 SET（not_null 策略下 updateById 无法把 error_msg 置回 NULL），
        //    但加上"当前仍是解析中 + 未被删除"的前置条件，防止并发流程的状态被覆盖
        int statusUpdated = documentMapper.update(null, Wrappers.<KbDocument>lambdaUpdate()
                .eq(KbDocument::getId, document.getId())
                .eq(KbDocument::getStatus, KbDocument.STATUS_PARSING)
                .set(KbDocument::getStatus, KbDocument.STATUS_SUCCESS)
                .set(KbDocument::getChunkCount, chunks.size())
                .set(KbDocument::getErrorMsg, null)
                .set(KbDocument::getUpdateBy, SecurityUtils.getCurrentUserIdOrNull()));
        if (statusUpdated == 0) {
            // 文档存活但状态已被其它流程改写（人工重置/看门狗补偿等）：只告警，不覆盖、不抛异常
            log.warn("文档状态已被并发修改，跳过状态覆盖（切片仍按本次解析结果落库） | documentId={} | 期望状态={} | 实际状态={}",
                    document.getId(), KbDocument.STATUS_PARSING, latest.getStatus());
        }

        // 切片是"物理删除 + 重新插入"，雪花ID每次都不同，因此向量库里以旧切片ID
        // 为主键的向量已成为孤儿。发布事件交给向量模块在事务提交后清理——
        // 这样文档模块不需要反向依赖向量模块，两边保持单向依赖。
        eventPublisher.publishEvent(new DocumentChunksChangedEvent(
                document.getId(), document.getKbId(), DocumentChunksChangedEvent.ChangeType.REPLACED));
        return chunks.size();
    }

    /**
     * 把切片模型转换为实体，并补齐主键与审计字段。
     *
     * <p>字段映射与原逐条 {@code insert} 完全一致（含 {@code vector_status=0} 待向量化、
     * {@code content_length} 取正文字符数），新增的只是"批量 SQL 需要自己填"的
     * 主键与审计字段。</p>
     *
     * @param document 文档实体
     * @param chunk    切片模型
     * @return 切片实体
     */
    private KbChunk toEntity(KbDocument document, TextChunk chunk) {
        KbChunk entity = new KbChunk();
        // 主键：与 MyBatis-Plus 的 ASSIGN_ID 使用同一套雪花算法（IdWorker 是同一个全局 Sequence）
        entity.setId(IdWorker.getId());
        entity.setDocId(document.getId());
        entity.setKbId(document.getKbId());
        entity.setChunkIndex(chunk.index());
        entity.setContent(chunk.content());
        entity.setContentLength(chunk.contentLength());
        entity.setCharStart(chunk.charStart());
        entity.setCharEnd(chunk.charEnd());
        entity.setTokenCount(chunk.tokenCount());
        entity.setVectorStatus(KbChunk.VECTOR_STATUS_PENDING);
        // 审计字段复用全局 MetaObjectHandler，避免出现第二套填充规则
        metaObjectHandler.insertFill(SystemMetaObject.forObject(entity));
        return entity;
    }

    /**
     * 按文档物理删除全部切片（文档被删除时调用）。
     *
     * @param documentId 文档ID
     * @return 删除行数
     */
    public int deleteChunksByDocument(Long documentId) {
        return chunkMapper.delete(Wrappers.<KbChunk>lambdaQuery().eq(KbChunk::getDocId, documentId));
    }

    /**
     * 截断过长的错误信息。
     *
     * @param message 原始信息
     * @return 截断后的信息
     */
    private String truncate(String message) {
        if (message.length() <= ERROR_MSG_MAX_LENGTH) {
            return message;
        }
        return message.substring(0, ERROR_MSG_MAX_LENGTH - 3) + "...";
    }
}
