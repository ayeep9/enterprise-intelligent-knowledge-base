package com.enterprise.kb.document.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.enterprise.kb.document.entity.KbChunk;
import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.mapper.KbChunkMapper;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.infrastructure.db.DeadlockRetryExecutor;
import com.enterprise.kb.vector.service.VectorDeleteService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 文档删除入口（事务外层包一层死锁重试 + 向量删除补偿）。
 *
 * <p><b>为什么需要它</b>：删除事务内部的加锁顺序是「文档 → 切片 → 知识库」，
 * 而解析落库（{@code DocumentParsePersistence#replaceChunksAndMarkSuccess}）是
 * 「切片 → 文档」，两者并发时构成经典的 AB-BA 锁环；InnoDB 检测到死锁后会挑一个
 * 事务作为牺牲者回滚（错误码 1213）。解析侧早已由 {@link DeadlockRetryExecutor} 兜底，
 * 删除侧此前没有接入，于是死锁的失败方几乎总是用户的删除请求——用户看到 500/系统错误。</p>
 *
 * <p><b>重试必须放在事务外层</b>：死锁发生时 MySQL 已经回滚了整个事务，
 * 若在同一事务内重试，只会二次失败（事务已被标记回滚）。因此本类<b>不</b>标注
 * {@code @Transactional}，而是通过 Spring 代理调用事务方法
 * {@link DocumentService#deleteDocumentInTransaction(Long)}，由重试器在事务外包裹：
 * 每次重试都会开启一个<b>全新事务</b>。这与解析链路
 * （{@code DocumentParseWorker} 包裹 {@code replaceChunksAndMarkSuccess}）完全同构。</p>
 *
 * <p><b>向量清理为什么放在这里（P2-01）</b>：MySQL 与 Milvus 是两套系统，删除只能是两段式。
 * 事务提交后再删向量，失败由 {@link VectorDeleteService} 落死信并退避补偿：
 * 既不回滚用户已完成的删除，也不会让"已删除文档的向量"永久残留。
 * 删除前读取 {@code kbId} 与切片ID 只是为了在死信里留下排查线索
 * （事务提交后切片已被物理删除，无从追溯），仅为只读查询，不改变任何事务语义。</p>
 *
 * <p><b>刻意不改加锁顺序</b>：统一两条链路的加锁顺序需要改动解析落库的语句次序，
 * 影响面远大于一次重试；当前把死锁当作"可预期的并发代价"用重试吸收，
 * 数据一致性仍由事务原子性保证（重试耗尽时整个删除回滚，不会留下半删状态）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DocumentDeletionService {

    private final DocumentService documentService;

    private final KbDocumentMapper documentMapper;

    private final KbChunkMapper chunkMapper;

    private final VectorDeleteService vectorDeleteService;

    private final DeadlockRetryExecutor deadlockRetry;

    /**
     * 删除文档（含切片、计数与向量清理），死锁时自动重试。
     *
     * @param id 文档ID
     */
    public void deleteDocument(Long id) {
        // 死信排查线索：知识库ID + 切片ID。删除事务提交后切片会被物理删除，因此只能在这里先读
        KbDocument document = documentMapper.selectById(id);
        Long kbId = document == null ? null : document.getKbId();
        List<Long> chunkIds = chunkMapper.selectList(Wrappers.<KbChunk>lambdaQuery()
                        .eq(KbChunk::getDocId, id))
                .stream()
                .map(KbChunk::getId)
                .toList();

        // action 里带上文档ID：并发删除时日志才能对上是哪一篇文档在反复进入死锁
        deadlockRetry.execute("删除文档 documentId=" + id,
                () -> {
                    documentService.deleteDocumentInTransaction(id);
                    return null;
                });

        // 事务提交后再删向量：失败写死信，由补偿任务退避重试，绝不因此回滚用户已完成的删除
        vectorDeleteService.vectorBatchDelete(id, kbId, chunkIds);
        log.debug("文档删除完成 | documentId={} | 待清理切片={} | 重试指标={}",
                id, chunkIds.size(), deadlockRetry.metrics());
    }
}
