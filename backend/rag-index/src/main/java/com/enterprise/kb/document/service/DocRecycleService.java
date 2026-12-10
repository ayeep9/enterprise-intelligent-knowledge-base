package com.enterprise.kb.document.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.enterprise.kb.async.constant.AsyncTaskResourceType;
import com.enterprise.kb.async.constant.AsyncTaskType;
import com.enterprise.kb.async.service.AsyncTaskService;
import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.storage.FileStorage;
import com.enterprise.kb.common.storage.StorageException;
import com.enterprise.kb.document.config.DocRecycleProperties;
import com.enterprise.kb.document.dto.DocRecycleBatchTask;
import com.enterprise.kb.document.dto.DocRecycleCompensationResult;
import com.enterprise.kb.document.dto.DocRecycleItemResponse;
import com.enterprise.kb.document.dto.DocRecycleOpsSummary;
import com.enterprise.kb.document.entity.KbChunk;
import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.mapper.KbChunkMapper;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.document.store.DocRecycleBatchStore;
import com.enterprise.kb.knowledgebase.entity.KnowledgeBase;
import com.enterprise.kb.knowledgebase.mapper.KnowledgeBaseMapper;
import com.enterprise.kb.knowledgebase.service.KbCountRecalcService;
import com.enterprise.kb.vector.service.VectorDeleteService;
import com.enterprise.kb.vector.service.VectorizationWorker;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 【P2-13】文档回收站：查看 / 恢复 / 永久物理删除。
 *
 * <p><b>为什么需要它</b>：P2-12 补齐了知识库级回收站，但知识库内的文档同样支持逻辑删除
 * （{@code kb_document.deleted}），误删后只能改库找回。本服务补齐文档级闭环。</p>
 *
 * <p><b>删除语义（P6-02/D7 修正）</b>：删除文档只做<b>软删除</b>——
 * 保留 MinIO 文件、{@code kb_chunk} 切片与文档元数据，仅清理 Milvus 向量
 * （检索路径会按切片 ID 回查文档，向量必须清掉，否则删掉的文档还能被检索命中）。
 * 旧实现把文件、切片、向量一起物理销毁，回收站里只剩一条元数据，
 * "恢复"出来的是一个检索不到、下载不了的空壳，这正是 T-001 记录的 D7 缺陷。</p>
 *
 * <p><b>恢复语义</b></p>
 * <ul>
 *     <li>恢复对象是文档本身（{@code deleted = 0}，并清空 {@code delete_time}）；</li>
 *     <li><b>校验所属知识库状态</b>：若知识库已逻辑删除，文档<b>禁止恢复</b>并返回明确业务错误
 *         （否则会出现"挂在已删知识库下的存活文档"，破坏数据一致性）；</li>
 *     <li><b>重建向量</b>：切片文本仍在，恢复时把切片状态重置为待向量化并<b>同步</b>重建向量，
 *         保证接口返回时文档已经可以被检索到；</li>
 *     <li>恢复成功后自动调用 <b>P2-08 计数重算</b>（{@code KbCountRecalcService#recalcSingle}），
 *         修正所属知识库 {@code doc_count}，保证 Redis / 数据库 / 真实存活行数三方对齐；</li>
 *     <li>若同库已存在相同 MD5 的存活文档（{@code alive_file_md5} 唯一索引），恢复会失败并给出明确原因。</li>
 * </ul>
 *
 * <p><b>永久删除的边界</b>：仅回收站内（{@code deleted = 1}）文档可物理删除（SQL 双重保护）。
 * 物理删除会依次清理 Milvus 向量、{@code kb_chunk} 切片、MinIO 对象与 {@code kb_document} 元数据行。
 * 回收站<b>不会无限保留</b>：超过 {@code kb.doc.recycle.retention-days}（默认 30 天）的软删除文档
 * 由 {@link DocRecyclePurgeJob} 定时物理清理，并在清理前给出运维视图（{@link #opsSummary()}）。</p>
 *
 * <p><b>字段说明</b>：删除时间取 {@code kb_document.delete_time}（软删除时写入），
 * 迁移前的历史数据在 42 号迁移中已用 {@code update_time} 回填。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DocRecycleService {

    /** 单次批量上限 */
    private static final int BATCH_MAX = 50;

    /** 分页单页上限 */
    private static final long PAGE_SIZE_MAX = 100L;

    private final KbDocumentMapper kbDocumentMapper;

    private final KnowledgeBaseMapper knowledgeBaseMapper;

    /** 【P2-08】计数重算：恢复后校正所属知识库 doc_count */
    private final KbCountRecalcService countRecalcService;

    private final DocRecycleBatchStore batchStore;

    /** 【P2-26】异步任务中心：批量恢复/永久删除统一登记持久化任务记录并上报进度 */
    private final AsyncTaskService asyncTaskService;

    /** 【P6-02/D7】切片读写：恢复时重置向量状态，物理清理时删除切片 */
    private final KbChunkMapper chunkMapper;

    /** 【P6-02/D7】恢复时同步重建向量（切片文本仍在，无需重新解析文件） */
    private final VectorizationWorker vectorizationWorker;

    /** 【P6-02/D7】物理清理时删除 Milvus 向量（失败进死信，由补偿任务重试） */
    private final VectorDeleteService vectorDeleteService;

    /** 【P6-02/D7】物理清理时删除 MinIO 对象 */
    private final FileStorage fileStorage;

    /** 【P6-02/D7】回收站保留策略（保留天数、清理批次等） */
    private final DocRecycleProperties properties;

    private ExecutorService executor;

    @PostConstruct
    public void init() {
        if (executor != null && !executor.isShutdown()) {
            executor.shutdownNow();
        }
        executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "doc-recycle-batch");
            thread.setDaemon(true);
            return thread;
        });
        batchStore.clearStaleLockOnStartup();
        log.info("文档回收站服务已就绪 | 批量上限={} 条 | 任务保留 7 天", BATCH_MAX);
    }

    @PreDestroy
    void shutdown() {
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    // ------------------------------------------------------------------
    // 查询
    // ------------------------------------------------------------------

    /**
     * 分页查询文档回收站（仅逻辑删除文档）。
     *
     * <p>【P6-03 任务 1.3】保留原 6 参签名作为便捷入口（按创建时间筛选），
     * 新增 8 参重载支持按<b>删除时间</b>筛选——运维排查"某天批量删掉又没恢复"的场景时，
     * 创建时间根本不解决问题。</p>
     *
     * @param kbId      知识库ID（可空）
     * @param fileName  文档名称关键字（可空）
     * @param startTime 创建时间起（可空）
     * @param endTime   创建时间止（可空）
     * @param current   页码
     * @param size      每页条数（上限 100）
     * @return 分页结果
     */
    public PageResult<DocRecycleItemResponse> page(Long kbId, String fileName,
                                                   LocalDateTime startTime, LocalDateTime endTime,
                                                   long current, long size) {
        return page(kbId, fileName, startTime, endTime, null, null, current, size);
    }

    /**
     * 分页查询文档回收站（支持按删除时间筛选）。
     *
     * @param kbId            知识库ID（可空）
     * @param fileName        文档名称关键字（可空）
     * @param startTime       创建时间起（可空）
     * @param endTime         创建时间止（可空）
     * @param deleteTimeStart 删除时间起（可空）
     * @param deleteTimeEnd   删除时间止（可空）
     * @param current         页码
     * @param size            每页条数（上限 100）
     * @return 分页结果
     */
    public PageResult<DocRecycleItemResponse> page(Long kbId, String fileName,
                                                   LocalDateTime startTime, LocalDateTime endTime,
                                                   LocalDateTime deleteTimeStart, LocalDateTime deleteTimeEnd,
                                                   long current, long size) {
        long pageNo = Math.max(1L, current);
        long pageSize = Math.min(PAGE_SIZE_MAX, Math.max(1L, size));
        long total = kbDocumentMapper.countDeleted(kbId, fileName, startTime, endTime,
                deleteTimeStart, deleteTimeEnd);
        List<KbDocument> rows = kbDocumentMapper.pageDeleted(kbId, fileName, startTime, endTime,
                deleteTimeStart, deleteTimeEnd, (pageNo - 1) * pageSize, pageSize);
        List<DocRecycleItemResponse> records = rows.stream().map(this::toResponse).toList();
        return new PageResult<>(records, total, pageNo, pageSize);
    }

    /**
     * 回收站单条文档详情。
     *
     * @param id 文档ID
     * @return 详情
     */
    public DocRecycleItemResponse detail(Long id) {
        return toResponse(requireDeleted(id));
    }

    // ------------------------------------------------------------------
    // 恢复
    // ------------------------------------------------------------------

    /**
     * 单文档恢复（同步：SQL + 一次计数重算，毫秒级）。
     *
     * @param id 文档ID
     * @return 任务快照（total=1，含该条结果）
     */
    public DocRecycleBatchTask restoreOne(Long id) {
        DocRecycleBatchTask task = newTask(DocRecycleBatchTask.TYPE_RESTORE, List.of(id));
        restoreInternal(id, task);
        task.setProcessed(task.getTotal());
        task.setStatus(DocRecycleBatchTask.STATUS_COMPLETED);
        task.setEndTime(LocalDateTime.now());
        task.setMessage(summary(task));
        batchStore.save(task);
        return task;
    }

    /**
     * 批量恢复（异步，单条失败不中断）。
     *
     * @param ids 文档ID列表（≤50）
     * @return 任务快照（含 taskId）
     */
    public DocRecycleBatchTask batchRestore(List<Long> ids) {
        return startBatch(DocRecycleBatchTask.TYPE_RESTORE, ids);
    }

    /**
     * 批量永久物理删除（异步，单条失败不中断）。
     *
     * @param ids 文档ID列表（≤50）
     * @return 任务快照（含 taskId）
     */
    public DocRecycleBatchTask batchRemove(List<Long> ids) {
        return startBatch(DocRecycleBatchTask.TYPE_REMOVE, ids);
    }

    /**
     * 查询批量任务进度与明细。
     *
     * @param taskId 任务ID
     * @return 任务快照
     */
    public DocRecycleBatchTask status(String taskId) {
        return batchStore.find(taskId).orElseThrow(() -> new BusinessException(
                ResultCode.RESOURCE_NOT_FOUND, "批量任务不存在或已过期（保留 7 天）：taskId=" + taskId));
    }

    // ------------------------------------------------------------------
    // 内部实现
    // ------------------------------------------------------------------

    private DocRecycleItemResponse toResponse(KbDocument document) {
        KnowledgeBase base = document.getKbId() == null ? null : knowledgeBaseMapper.selectById(document.getKbId());
        return DocRecycleItemResponse.of(document,
                base == null ? null : base.getName(), base == null);
    }

    private DocRecycleBatchTask startBatch(String type, List<Long> ids) {
        List<Long> distinctIds = normalize(ids);
        DocRecycleBatchTask task = newTask(type, distinctIds);
        // 【P2-26】登记到异步任务中心：Redis 快照仍按原样工作（原有逻辑不变），
        // 额外落一条持久化任务记录，供"异步任务管理"页面检索/查看详情/取消。
        Long targetKbId = resolveKbId(distinctIds);
        String asyncTaskId = asyncTaskService.create(DocRecycleBatchTask.TYPE_RESTORE.equals(type)
                        ? AsyncTaskType.DOC_BATCH_RESTORE : AsyncTaskType.DOC_BATCH_PURGE,
                // 【P2-28】绑定资源：同库批量 → KB+kbId（按库判权）；跨库批量 → 不绑定（全局任务，仅管理员可查看）
                targetKbId == null ? null : AsyncTaskResourceType.KB, targetKbId,
                targetKbId, distinctIds, distinctIds.size()).getTaskId();
        task.setAsyncTaskId(asyncTaskId);
        batchStore.save(task);
        String token = batchStore.tryLock(Duration.ofMinutes(10)).orElse(null);
        if (token == null) {
            task.setStatus(DocRecycleBatchTask.STATUS_COMPLETED);
            task.setEndTime(LocalDateTime.now());
            task.setMessage("已有文档回收站批量任务运行中（分布式锁被占用），本次未执行");
            batchStore.save(task);
            asyncTaskService.markFinished(asyncTaskId, 0, 0, task.getMessage());
            return task;
        }
        executor.submit(() -> run(task, distinctIds, token));
        log.info("【P2-13】文档回收站批量任务已创建 | taskId={} | asyncTaskId={} | type={} | 条数={}",
                task.getTaskId(), asyncTaskId, type, distinctIds.size());
        return task;
    }

    private DocRecycleBatchTask newTask(String type, List<Long> ids) {
        DocRecycleBatchTask task = new DocRecycleBatchTask();
        task.setTaskId(UUID.randomUUID().toString().replace("-", ""));
        task.setType(type);
        task.setStatus(DocRecycleBatchTask.STATUS_RUNNING);
        task.setTotal(ids.size());
        task.setStartTime(LocalDateTime.now());
        task.setMessage("任务已创建，正在执行");
        return task;
    }

    private List<Long> normalize(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "请至少选择一条文档");
        }
        List<Long> distinctIds = ids.stream().filter(Objects::nonNull).distinct().toList();
        if (distinctIds.isEmpty()) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "请至少选择一条文档");
        }
        if (distinctIds.size() > BATCH_MAX) {
            throw new BusinessException(ResultCode.PARAM_ERROR,
                    "单次批量操作最多 " + BATCH_MAX + " 条，当前提交 " + distinctIds.size() + " 条");
        }
        return distinctIds;
    }

    private void run(DocRecycleBatchTask task, List<Long> ids, String token) {
        boolean cancelled = false;
        try {
            for (Long id : ids) {
                // 【P2-26】每轮检查取消标记：任务中心点了"取消"就尽早停下来（跑完当前条目）
                if (task.getAsyncTaskId() != null && asyncTaskService.isCancelled(task.getAsyncTaskId())) {
                    cancelled = true;
                    log.info("【P2-26】批量任务被取消，提前结束 | asyncTaskId={} | 已处理={}",
                            task.getAsyncTaskId(), task.getProcessed());
                    break;
                }
                if (DocRecycleBatchTask.TYPE_RESTORE.equals(task.getType())) {
                    restoreInternal(id, task);
                } else {
                    removeInternal(id, task);
                }
                task.setProcessed(task.getProcessed() + 1);
                // 【P2-26】进度上报（与 Redis 快照同频，保持两边一致）
                if (task.getAsyncTaskId() != null) {
                    asyncTaskService.reportProgress(task.getAsyncTaskId(), task.getProcessed(), task.getFailed());
                }
                if (task.getProcessed() % 10 == 0) {
                    batchStore.save(task);
                }
            }
        } catch (Exception ex) {
            task.setFailed(task.getFailed() + 1);
            log.error("【P2-13】文档回收站批量任务异常 | taskId={}", task.getTaskId(), ex);
            if (task.getAsyncTaskId() != null) {
                asyncTaskService.markFailed(task.getAsyncTaskId(), task.getProcessed(), task.getFailed(), ex);
            }
        } finally {
            task.setStatus(DocRecycleBatchTask.STATUS_COMPLETED);
            task.setEndTime(LocalDateTime.now());
            task.setMessage(cancelled ? "任务已取消（已处理 " + task.getProcessed() + " 条）" : summary(task));
            batchStore.save(task);
            batchStore.releaseLock(token);
            if (task.getAsyncTaskId() != null && !cancelled) {
                asyncTaskService.markFinished(task.getAsyncTaskId(), task.getProcessed(), task.getFailed(),
                        task.getMessage());
            }
            log.info("【P2-13】文档回收站批量任务完成 | taskId={} | {}", task.getTaskId(), task.getMessage());
        }
    }

    /**
     * 【P2-26】推断任务关联的知识库ID：所有文档同库时记录该库，跨库则为空。
     *
     * @param ids 文档ID列表
     * @return 知识库ID或 null
     */
    private Long resolveKbId(List<Long> ids) {
        Long kbId = null;
        for (Long id : ids) {
            KbDocument document = kbDocumentMapper.selectDeletedById(id);
            if (document == null || document.getKbId() == null) {
                return null;
            }
            if (kbId == null) {
                kbId = document.getKbId();
            } else if (!kbId.equals(document.getKbId())) {
                return null;
            }
        }
        return kbId;
    }

    /** 恢复单条（校验知识库状态 + 幂等） */
    private void restoreInternal(Long id, DocRecycleBatchTask task) {
        KbDocument deleted = kbDocumentMapper.selectDeletedById(id);
        if (deleted == null) {
            if (kbDocumentMapper.selectById(id) != null) {
                skip(task, id, null, null, "该文档未删除，无需恢复（跳过）");
            } else {
                skip(task, id, null, null, "文档不存在（跳过）");
            }
            return;
        }
        KnowledgeBase base = deleted.getKbId() == null ? null : knowledgeBaseMapper.selectById(deleted.getKbId());
        if (base == null) {
            // 所属知识库已删除：禁止恢复（否则会出现挂在已删知识库下的存活文档）
            task.setFailed(task.getFailed() + 1);
            addResult(task, deleted, true, false,
                    "所属知识库已删除，禁止恢复该文档；请先恢复知识库（kbId=" + deleted.getKbId() + "）");
            log.warn("【P2-13】恢复被拒绝：所属知识库已删除 | docId={} | kbId={}", id, deleted.getKbId());
            return;
        }
        try {
            int rows = kbDocumentMapper.restoreDeleted(id);
            if (rows == 0) {
                skip(task, id, deleted.getKbId(), deleted.getFileName(), "状态已变化，跳过（幂等）");
                return;
            }
            // 【P6-02/D7】删除时已清理 Milvus 向量，这里用保留的切片文本同步重建，
            // 否则恢复出来的文档检索不到 —— 旧实现"恢复后是空壳"的根因就在这一步缺失。
            chunkMapper.resetVectorStatusByDocId(id);
            boolean vectorReady = vectorizationWorker.revectorizeDocument(id);
            // 恢复后校正所属知识库计数（DB / Redis / 真实存活行数三方对齐）
            long alive = kbDocumentMapper.countAliveByKbId(base.getId());
            countRecalcService.recalcSingle(base.getId());
            task.setSuccess(task.getSuccess() + 1);
            addResult(task, deleted, true, true,
                    "已恢复；知识库「" + base.getName() + "」计数已校正（存活文档 " + alive + " 篇）；"
                            + (vectorReady ? "向量已重建，可正常检索" : "向量重建未完成，详见服务端日志"));
            log.info("【P2-13】文档已恢复 | docId={} | kbId={} | 存活文档={} | 向量回填={}",
                    id, base.getId(), alive, vectorReady);
        } catch (DuplicateKeyException ex) {
            task.setFailed(task.getFailed() + 1);
            addResult(task, deleted, true, false,
                    "恢复失败：该知识库已存在内容相同的存活文档（MD5 冲突），请先处理重复文档");
            log.warn("【P2-13】恢复失败：MD5 冲突 | docId={} | kbId={}", id, deleted.getKbId());
        } catch (Exception ex) {
            task.setFailed(task.getFailed() + 1);
            addResult(task, deleted, true, false, "恢复失败：" + ex.getMessage());
            log.error("【P2-13】恢复异常 | docId={}", id, ex);
        }
    }

    /** 永久物理删除单条（仅回收站内可删） */
    private void removeInternal(Long id, DocRecycleBatchTask task) {
        KbDocument deleted = kbDocumentMapper.selectDeletedById(id);
        if (deleted == null) {
            if (kbDocumentMapper.selectById(id) != null) {
                skip(task, id, null, null, "该文档处于正常状态，禁止物理删除（仅回收站内可删）");
            } else {
                skip(task, id, null, null, "记录不存在，跳过（幂等）");
            }
            return;
        }
        String error = purgePhysical(deleted);
        if (error == null) {
            task.setSuccess(task.getSuccess() + 1);
            addResult(task, deleted, true, true,
                    "已永久删除（含 MinIO 文件、Milvus 向量、切片与元数据）");
            log.info("【P2-13】文档已物理删除 | docId={} | kbId={}", id, deleted.getKbId());
        } else {
            task.setFailed(task.getFailed() + 1);
            addResult(task, deleted, true, false, "删除失败：" + error);
        }
    }

    /**
     * 【P6-02/D7】物理删除一条回收站文档的全部数据。
     *
     * <p><b>清理顺序</b>：向量 → 切片 → 对象存储 → 元数据。元数据最后删，
     * 这样中途失败时文档仍在回收站里，下次清理还能重做（幂等）；
     * 反过来先删元数据会让剩余的向量/切片变成永久孤儿。</p>
     *
     * <p><b>对象删除是有意容错的</b>：S3/MinIO 删除不存在的 key 是幂等成功，
     * 但网络抖动会抛 {@link StorageException}。此处降级为告警并继续，
     * 因为对象键由 {@code kbId + md5} 决定，即使残留也不会被新文档误用，
     * 且运维可用对象存储生命周期规则兜底回收；让整条清理失败反而会阻塞保留期策略。</p>
     *
     * @param document 回收站文档（{@code deleted = 1}）
     * @return null = 成功；非 null = 失败原因
     */
    private String purgePhysical(KbDocument document) {
        Long docId = document.getId();
        try {
            List<Long> chunkIds = chunkMapper.selectList(Wrappers.<KbChunk>lambdaQuery()
                            .eq(KbChunk::getDocId, docId))
                    .stream().map(KbChunk::getId).toList();
            if (!chunkIds.isEmpty()) {
                // 失败不抛异常：返回 false 并写入向量删除死信表，由补偿任务重试
                vectorDeleteService.vectorBatchDelete(docId, document.getKbId(), chunkIds);
            }
            int chunks = chunkMapper.deleteByDocId(docId);
            removeObjectQuietly(document.getObjectKey());
            int rows = kbDocumentMapper.purgeDeleted(docId);
            if (rows == 0) {
                return "元数据已被并发删除（影响行数为 0）";
            }
            if (document.getKbId() != null) {
                countRecalcService.recalcSingle(document.getKbId());
            }
            log.info("【P6-02/D7】回收站文档物理清理完成 | docId={} | kbId={} | 删除切片={} | objectKey={}",
                    docId, document.getKbId(), chunks, document.getObjectKey());
            return null;
        } catch (Exception ex) {
            log.error("【P6-02/D7】回收站文档物理清理失败 | docId={}", docId, ex);
            return ex.getMessage();
        }
    }

    /**
     * 删除对象存储文件；失败只告警，不中断清理（见 {@link #purgePhysical}）。
     *
     * @param objectKey 对象键
     */
    private void removeObjectQuietly(String objectKey) {
        if (objectKey == null || objectKey.isBlank()) {
            return;
        }
        try {
            fileStorage.removeObject(objectKey);
        } catch (StorageException ex) {
            log.warn("【P6-02/D7】对象存储删除失败（已跳过，建议用生命周期规则兜底）| objectKey={} | 原因={}",
                    objectKey, ex.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // 【P6-02/D7】保留期物理清理（定时任务与运维视图共用）
    // ------------------------------------------------------------------

    /**
     * 物理清理已超过保留期的回收站文档（分批，幂等）。
     *
     * <p>由 {@link DocRecyclePurgeJob} 定时调用，也可被运维手动触发。
     * 每批最多 {@code purge-batch-size} 条，批间 sleep 由配置控制，避免长事务与锁表。</p>
     *
     * @return 实际清理条数
     */
    public int purgeExpired() {
        if (!properties.isEnabled()) {
            log.debug("【P6-02/D7】回收站物理清理未启用，跳过");
            return 0;
        }
        LocalDateTime cutoff = LocalDateTime.now().minusDays(properties.effectiveRetentionDays());
        int batchSize = properties.effectivePurgeBatchSize();
        int purged = 0;
        int failed = 0;
        while (true) {
            List<KbDocument> batch = kbDocumentMapper.pageExpired(cutoff, batchSize);
            if (batch.isEmpty()) {
                break;
            }
            for (KbDocument document : batch) {
                if (purgePhysical(document) == null) {
                    purged++;
                } else {
                    failed++;
                }
            }
            sleepBriefly(properties.effectivePurgeBatchSleepMs());
            if (batch.size() < batchSize) {
                break;
            }
        }
        if (purged > 0 || failed > 0) {
            log.info("【P6-02/D7】回收站过期清理结束 | 截止时间={} | 保留天数={} | 成功={} | 失败={}",
                    cutoff, properties.effectiveRetentionDays(), purged, failed);
        }
        return purged;
    }

    /**
     * 回收站运维视图：保留策略 + 当前规模 + 过期待清理数量。
     *
     * @return 运维视图
     */
    public DocRecycleOpsSummary opsSummary() {
        LocalDateTime cutoff = LocalDateTime.now().minusDays(properties.effectiveRetentionDays());
        return DocRecycleOpsSummary.builder()
                .purgeEnabled(properties.isEnabled())
                .retentionDays(properties.effectiveRetentionDays())
                .purgeCron(properties.getPurgeCron())
                .totalDeleted(kbDocumentMapper.countAllDeleted())
                .expiredCount(kbDocumentMapper.countExpired(cutoff))
                .generatedAt(LocalDateTime.now())
                .build();
    }

    /**
     * 过期待清理文档预览（按删除时间升序，最多 {@code limit} 条）。
     *
     * @param limit 条数上限（1 ~ 500）
     * @return 回收站条目列表
     */
    public List<DocRecycleItemResponse> opsExpired(int limit) {
        int safeLimit = Math.min(500, Math.max(1, limit));
        LocalDateTime cutoff = LocalDateTime.now().minusDays(properties.effectiveRetentionDays());
        return kbDocumentMapper.pageExpired(cutoff, safeLimit).stream()
                .map(this::toResponse)
                .toList();
    }

    /**
     * 批间短暂休眠，避免连续清理给数据库造成压力。
     *
     * @param millis 休眠毫秒数
     */
    private void sleepBriefly(long millis) {
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 【P6-03 任务 1.3】回收站单条文档的向量补偿：立即重试一次按文档删向量。
     *
     * <p>适用场景：软删除时 Milvus 抖动导致向量残留（已写死信但补偿任务还没轮到），
     * 运维在回收站列表里看到这篇文档、需要"就这一篇立刻清掉"。</p>
     *
     * <p>安全边界：只允许对 {@code deleted = 1} 的文档执行（存活文档走正常删除链路，
     * 避免运维误对线上文档清向量）；失败不抛异常，结果里说明已落死信。</p>
     *
     * @param id 文档ID
     * @return 补偿结果
     */
    public DocRecycleCompensationResult compensateVector(Long id) {
        KbDocument document = requireDeleted(id);
        List<Long> chunkIds = chunkMapper.selectList(Wrappers.<KbChunk>lambdaQuery()
                        .eq(KbChunk::getDocId, id))
                .stream()
                .map(KbChunk::getId)
                .toList();
        boolean deleted = vectorDeleteService.vectorBatchDelete(id, document.getKbId(), chunkIds);
        if (deleted) {
            log.info("回收站向量补偿成功 | documentId={} | kbId={} | 切片数={}",
                    id, document.getKbId(), chunkIds.size());
        } else {
            log.warn("回收站向量补偿失败（已写入死信，等待补偿任务） | documentId={} | kbId={} | 切片数={}",
                    id, document.getKbId(), chunkIds.size());
        }
        String message = deleted
                ? "向量已清理成功，可再次检索确认该文档不再命中"
                : "向量清理失败，已写入死信队列，稍后由补偿任务重试";
        return new DocRecycleCompensationResult(id, document.getKbId(), chunkIds.size(), deleted, message);
    }

    private void skip(DocRecycleBatchTask task, Long docId, Long kbId, String fileName, String message) {
        task.setSkipped(task.getSkipped() + 1);
        addResult(task, docId, kbId, fileName, false, false, message);
    }

    private void addResult(DocRecycleBatchTask task, KbDocument document,
                           boolean executed, boolean success, String message) {
        addResult(task, document.getId(), document.getKbId(), document.getFileName(),
                executed, success, message);
    }

    private void addResult(DocRecycleBatchTask task, Long docId, Long kbId, String fileName,
                           boolean executed, boolean success, String message) {
        if (task.getResults().size() < 200) {
            task.getResults().add(new DocRecycleBatchTask.DocRecycleItemResult(
                    docId, kbId, fileName, executed, success, message));
        }
    }

    private String summary(DocRecycleBatchTask task) {
        String typeText = DocRecycleBatchTask.TYPE_RESTORE.equals(task.getType()) ? "批量恢复" : "批量永久删除";
        return String.format("%s完成：总数=%s | 成功=%s | 失败=%s | 跳过=%s",
                typeText, task.getTotal(), task.getSuccess(), task.getFailed(), task.getSkipped());
    }

    private KbDocument requireDeleted(Long id) {
        KbDocument document = id == null ? null : kbDocumentMapper.selectDeletedById(id);
        if (document == null) {
            throw new BusinessException(ResultCode.RESOURCE_NOT_FOUND, "回收站中不存在该文档：id=" + id);
        }
        return document;
    }
}
