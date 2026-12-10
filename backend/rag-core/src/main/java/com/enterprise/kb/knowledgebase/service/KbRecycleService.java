package com.enterprise.kb.knowledgebase.service;

import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.knowledgebase.dto.KbRecycleBatchTask;
import com.enterprise.kb.knowledgebase.dto.KbRecycleItemResponse;
import com.enterprise.kb.knowledgebase.entity.KnowledgeBase;
import com.enterprise.kb.knowledgebase.mapper.KnowledgeBaseMapper;
import com.enterprise.kb.knowledgebase.store.DocCountRedisStore;
import com.enterprise.kb.knowledgebase.store.KbRecycleBatchStore;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import com.enterprise.kb.common.trace.TraceContext;

/**
 * 【P2-12】知识库回收站：查看 / 恢复 / 永久物理删除。
 *
 * <p><b>为什么需要它</b>：知识库删除是逻辑删除（{@code deleted=1} + {@code delete_time}），
 * 但此前没有任何入口能看到这些数据，误删只能改库；本服务补齐回收站闭环。</p>
 *
 * <p><b>恢复语义（重要）</b></p>
 * <ul>
 *     <li>恢复对象是<b>知识库本身</b>：{@code deleted=0}、{@code delete_time=NULL}；</li>
 *     <li>知识库删除时其文档已被<b>级联逻辑删除</b>（对象存储/切片/向量同步清理），
 *         恢复知识库<b>不会</b>自动恢复其文档——因此恢复后按"存活文档行数"校正计数，
 *         计数通常为 0，且 Redis / 数据库 / 真实行数三者一致；</li>
 *     <li>恢复后<b>自动触发 P2-08 计数重算</b>（{@code KbCountRecalcService#recalcSingle}），
 *         保证三方对齐；若此时恰好有重算任务在跑，重算接口会返回"未重复触发"，不影响恢复本身。</li>
 *     <li>若存活知识库已占用同名（{@code alive_name} 唯一索引），恢复会失败并给出明确原因。</li>
 * </ul>
 *
 * <p><b>永久删除的边界</b>：仅回收站内（{@code deleted=1}）的知识库可物理删除；
 * 正常状态知识库<b>永远</b>删不动（SQL 自带 {@code AND deleted = 1} 双重保护）。
 * 删除范围＝知识库行 + 成员关系 + 其文档元数据（{@code kb_document}），
 * <b>不删除 MinIO 文件与 Milvus 向量</b>，也不删除 {@code kb_chunk}。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KbRecycleService {

    /** 单次批量上限 */
    private static final int BATCH_MAX = 50;

    /** 分页单页上限 */
    private static final long PAGE_SIZE_MAX = 100L;

    private final KnowledgeBaseMapper knowledgeBaseMapper;

    private final KbDocumentMapper kbDocumentMapper;

    private final KbRecycleBatchStore batchStore;

    /** 【P2-08】计数重算：恢复后校正 doc_count（DB + Redis） */
    private final KbCountRecalcService countRecalcService;

    private final DocCountRedisStore docCountRedisStore;

    private final StringRedisTemplate redisTemplate;

    private ExecutorService executor;

    @PostConstruct
    public void init() {
        if (executor != null && !executor.isShutdown()) {
            executor.shutdownNow();
        }
        executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "kb-recycle-batch");
            thread.setDaemon(true);
            return thread;
        });
        batchStore.clearStaleLockOnStartup();
        log.info("知识库回收站服务已就绪 | 批量上限={} 条 | 任务保留 7 天", BATCH_MAX);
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
     * 分页查询回收站（仅逻辑删除的知识库）。
     *
     * @param name      名称关键字（可空）
     * @param startTime 创建时间起（可空）
     * @param endTime   创建时间止（可空）
     * @param current   页码
     * @param size      每页条数（上限 100）
     * @return 分页结果
     */
    public PageResult<KbRecycleItemResponse> page(String name, LocalDateTime startTime, LocalDateTime endTime,
                                                  long current, long size) {
        long pageNo = Math.max(1L, current);
        long pageSize = Math.min(PAGE_SIZE_MAX, Math.max(1L, size));
        long total = knowledgeBaseMapper.countDeleted(name, startTime, endTime);
        List<KnowledgeBase> rows = knowledgeBaseMapper.pageDeleted(name, startTime, endTime,
                (pageNo - 1) * pageSize, pageSize);
        List<KbRecycleItemResponse> records = rows.stream()
                .map(base -> KbRecycleItemResponse.of(base,
                        kbDocumentMapper.countAliveByKbId(base.getId()),
                        kbDocumentMapper.countDeletedByKbId(base.getId())))
                .toList();
        return new PageResult<>(records, total, pageNo, pageSize);
    }

    /**
     * 回收站单条详情。
     *
     * @param id 知识库ID
     * @return 详情
     */
    public KbRecycleItemResponse detail(Long id) {
        KnowledgeBase base = requireDeleted(id);
        return KbRecycleItemResponse.of(base,
                kbDocumentMapper.countAliveByKbId(id), kbDocumentMapper.countDeletedByKbId(id));
    }

    // ------------------------------------------------------------------
    // 恢复
    // ------------------------------------------------------------------

    /**
     * 单知识库恢复（同步：SQL + 一次计数重算，毫秒级）。
     *
     * @param id 知识库ID
     * @return 任务快照（total=1，含该条结果）
     */
    public KbRecycleBatchTask restoreOne(Long id) {
        KbRecycleBatchTask task = newTask(KbRecycleBatchTask.TYPE_RESTORE, List.of(id));
        restoreInternal(id, task);
        task.setProcessed(task.getTotal());
        task.setStatus(KbRecycleBatchTask.STATUS_COMPLETED);
        task.setEndTime(LocalDateTime.now());
        task.setMessage(summary(task));
        batchStore.save(task);
        return task;
    }

    /**
     * 批量恢复（异步，单条失败不中断）。
     *
     * @param ids 知识库ID列表
     * @return 任务快照（含 taskId）
     */
    public KbRecycleBatchTask batchRestore(List<Long> ids) {
        return startBatch(KbRecycleBatchTask.TYPE_RESTORE, ids);
    }

    // ------------------------------------------------------------------
    // 永久物理删除
    // ------------------------------------------------------------------

    /**
     * 批量永久物理删除（异步，单条失败不中断）。
     *
     * @param ids 知识库ID列表
     * @return 任务快照（含 taskId）
     */
    public KbRecycleBatchTask batchRemove(List<Long> ids) {
        return startBatch(KbRecycleBatchTask.TYPE_REMOVE, ids);
    }

    /**
     * 查询批量任务进度。
     *
     * @param taskId 任务ID
     * @return 任务快照
     */
    public KbRecycleBatchTask status(String taskId) {
        return batchStore.find(taskId).orElseThrow(() -> new BusinessException(
                ResultCode.RESOURCE_NOT_FOUND, "批量任务不存在或已过期（保留 7 天）：taskId=" + taskId));
    }

    // ------------------------------------------------------------------
    // 内部实现
    // ------------------------------------------------------------------

    private KbRecycleBatchTask startBatch(String type, List<Long> ids) {
        List<Long> distinctIds = normalize(ids);
        KbRecycleBatchTask task = newTask(type, distinctIds);
        batchStore.save(task);
        String token = batchStore.tryLock(Duration.ofMinutes(10)).orElse(null);
        if (token == null) {
            task.setStatus(KbRecycleBatchTask.STATUS_COMPLETED);
            task.setMessage("已有回收站批量任务运行中（分布式锁被占用），本次未执行");
            task.setEndTime(LocalDateTime.now());
            batchStore.save(task);
            return task;
        }
        executor.submit(TraceContext.wrap(() -> run(task, distinctIds, token)));
        log.info("【P2-12】回收站批量任务已创建 | taskId={} | type={} | 条数={}",
                task.getTaskId(), type, distinctIds.size());
        return task;
    }

    private KbRecycleBatchTask newTask(String type, List<Long> ids) {
        KbRecycleBatchTask task = new KbRecycleBatchTask();
        task.setTaskId(UUID.randomUUID().toString().replace("-", ""));
        task.setType(type);
        task.setStatus(KbRecycleBatchTask.STATUS_RUNNING);
        task.setTotal(ids.size());
        task.setStartTime(LocalDateTime.now());
        task.setMessage("任务已创建，正在执行");
        return task;
    }

    private List<Long> normalize(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "请至少选择一条知识库");
        }
        List<Long> distinctIds = ids.stream().filter(Objects::nonNull).distinct().toList();
        if (distinctIds.isEmpty()) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "请至少选择一条知识库");
        }
        if (distinctIds.size() > BATCH_MAX) {
            throw new BusinessException(ResultCode.PARAM_ERROR,
                    "单次批量操作最多 " + BATCH_MAX + " 条，当前提交 " + distinctIds.size() + " 条");
        }
        return distinctIds;
    }

    private void run(KbRecycleBatchTask task, List<Long> ids, String token) {
        try {
            for (Long id : ids) {
                if (KbRecycleBatchTask.TYPE_RESTORE.equals(task.getType())) {
                    restoreInternal(id, task);
                } else {
                    removeInternal(id, task);
                }
                task.setProcessed(task.getProcessed() + 1);
                if (task.getProcessed() % 10 == 0) {
                    batchStore.save(task);
                }
            }
        } catch (Exception ex) {
            task.setFailed(task.getFailed() + 1);
            log.error("【P2-12】回收站批量任务异常 | taskId={}", task.getTaskId(), ex);
        } finally {
            task.setStatus(KbRecycleBatchTask.STATUS_COMPLETED);
            task.setEndTime(LocalDateTime.now());
            task.setMessage(summary(task));
            batchStore.save(task);
            batchStore.releaseLock(token);
            log.info("【P2-12】回收站批量任务完成 | taskId={} | {}", task.getTaskId(), task.getMessage());
        }
    }

    /** 恢复单条（幂等：未删除/不存在都走跳过分支） */
    private void restoreInternal(Long id, KbRecycleBatchTask task) {
        KnowledgeBase deleted = knowledgeBaseMapper.selectDeletedById(id);
        if (deleted == null) {
            if (knowledgeBaseMapper.selectById(id) != null) {
                skip(task, id, null, "该知识库未删除，无需恢复（跳过）");
            } else {
                skip(task, id, null, "知识库不存在（跳过）");
            }
            return;
        }
        try {
            int rows = knowledgeBaseMapper.restoreDeleted(id);
            if (rows == 0) {
                skip(task, id, deleted.getName(), "状态已变化，跳过（幂等）");
                return;
            }
            // 恢复后校正计数：DB / Redis / 真实存活行数三方对齐（复用 P2-08）
            long alive = kbDocumentMapper.countAliveByKbId(id);
            countRecalcService.recalcSingle(id);
            task.setSuccess(task.getSuccess() + 1);
            addResult(task, id, deleted.getName(), true, true,
                    "已恢复；计数已校正（存活文档 " + alive + " 篇）");
            log.info("【P2-12】知识库已恢复 | kbId={} | name={} | 存活文档={}", id, deleted.getName(), alive);
        } catch (org.springframework.dao.DuplicateKeyException ex) {
            task.setFailed(task.getFailed() + 1);
            addResult(task, id, deleted.getName(), true, false,
                    "恢复失败：已存在同名存活知识库（" + ResultCode.KB_NAME_EXISTS.getMessage() + "），请先重命名或处理冲突");
            log.warn("【P2-12】恢复失败：名称冲突 | kbId={} | name={}", id, deleted.getName());
        } catch (Exception ex) {
            task.setFailed(task.getFailed() + 1);
            addResult(task, id, deleted.getName(), true, false, "恢复失败：" + ex.getMessage());
            log.error("【P2-12】恢复异常 | kbId={}", id, ex);
        }
    }

    /** 永久物理删除单条（仅回收站内可删；正常状态永远删不动） */
    private void removeInternal(Long id, KbRecycleBatchTask task) {
        KnowledgeBase deleted = knowledgeBaseMapper.selectDeletedById(id);
        if (deleted == null) {
            if (knowledgeBaseMapper.selectById(id) != null) {
                skip(task, id, null, "该知识库处于正常状态，禁止物理删除（仅回收站内可删）");
            } else {
                skip(task, id, null, "记录不存在，跳过（幂等）");
            }
            return;
        }
        try {
            long docs = kbDocumentMapper.purgeByKbId(id);
            knowledgeBaseMapper.purgeMembers(id);
            int rows = knowledgeBaseMapper.purgeDeleted(id);
            if (rows > 0) {
                task.setSuccess(task.getSuccess() + 1);
                addResult(task, id, deleted.getName(), true, true,
                        "已永久删除元数据（文档行 " + docs + " 条；MinIO 文件与 Milvus 向量保留）");
                // 清理该库的 Redis 计数键，避免留下孤儿计数
                try {
                    redisTemplate.delete(DocCountRedisStore.COUNT_KEY_PREFIX + id);
                } catch (Exception ignored) {
                    // 计数键清理失败不影响删除结果
                }
                log.info("【P2-12】知识库已物理删除 | kbId={} | name={} | 文档行={}", id, deleted.getName(), docs);
            } else {
                task.setFailed(task.getFailed() + 1);
                addResult(task, id, deleted.getName(), true, false, "删除失败（影响行数为 0）");
            }
        } catch (Exception ex) {
            task.setFailed(task.getFailed() + 1);
            addResult(task, id, deleted.getName(), true, false, "删除失败：" + ex.getMessage());
            log.error("【P2-12】物理删除异常 | kbId={}", id, ex);
        }
    }

    private void skip(KbRecycleBatchTask task, Long id, String name, String message) {
        task.setSkipped(task.getSkipped() + 1);
        addResult(task, id, name, false, false, message);
    }

    private void addResult(KbRecycleBatchTask task, Long id, String name,
                           boolean executed, boolean success, String message) {
        if (task.getResults().size() < 200) {
            task.getResults().add(new KbRecycleBatchTask.KbRecycleItemResult(id, name, executed, success, message));
        }
    }

    private String summary(KbRecycleBatchTask task) {
        String typeText = KbRecycleBatchTask.TYPE_RESTORE.equals(task.getType()) ? "批量恢复" : "批量永久删除";
        return String.format("%s完成：总数=%s | 成功=%s | 失败=%s | 跳过=%s",
                typeText, task.getTotal(), task.getSuccess(), task.getFailed(), task.getSkipped());
    }

    private KnowledgeBase requireDeleted(Long id) {
        KnowledgeBase base = id == null ? null : knowledgeBaseMapper.selectDeletedById(id);
        if (base == null) {
            throw new BusinessException(ResultCode.RESOURCE_NOT_FOUND, "回收站中不存在该知识库：id=" + id);
        }
        return base;
    }
}
