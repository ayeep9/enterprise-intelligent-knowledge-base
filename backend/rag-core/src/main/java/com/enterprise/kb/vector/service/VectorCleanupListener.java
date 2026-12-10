package com.enterprise.kb.vector.service;

import com.enterprise.kb.common.event.DocumentChunksChangedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;

/**
 * 切片变更时清理向量库中的旧向量。
 *
 * <p><b>为什么必须清理</b>：切片采用物理删除 + 重新插入（雪花ID每次不同），
 * 所以重新解析之后，向量库里那些以旧切片ID为主键的向量就成了"孤儿"。
 * 不清掉的话：一来向量库无限膨胀，二来检索会召回这些指针，
 * 虽然回表取不到内容会被丢弃，但 topK 名额已经被它们占掉了，
 * 直接表现为"搜索结果莫名其妙变少"。</p>
 *
 * <p><b>为什么在事务提交之后执行</b>：向量库是外部系统，它短暂不可用不应导致
 * "文档删不掉"或"重新解析失败"。放在 {@code AFTER_COMMIT} 后，
 * 文档侧的事务已经落定，这里失败不会再影响用户动作。</p>
 *
 * <p><b>P2-01 变更</b>：本监听器不再直接调用向量库，而是统一走
 * {@link VectorDeleteService}（短时重试 + 失败落死信 + 退避补偿），
 * 因此失败不再"只留在日志里"。其中 {@code DELETED} 类型由删除入口
 * （{@code DocumentDeletionService#deleteDocument}）负责清理，这里直接跳过，
 * 避免同一次删除触发两次向量删除。</p>
 *
 * <p><b>{@code fallbackExecution = true}</b>：若将来有人在无事务上下文里发布该事件，
 * 监听器仍然会执行，而不是被静默忽略——静默忽略是这类解耦方案最容易踩的坑。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class VectorCleanupListener {

    private final VectorDeleteService vectorDeleteService;

    /**
     * 处理切片变更事件。
     *
     * @param event 事件
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onDocumentChunksChanged(DocumentChunksChangedEvent event) {
        if (event.type() == DocumentChunksChangedEvent.ChangeType.DELETED) {
            // 文档删除由 DocumentDeletionService 显式清理（带死信补偿），这里不重复删除
            log.debug("切片删除事件的向量清理已由删除入口负责 | documentId={} | kbId={}",
                    event.documentId(), event.kbId());
            return;
        }
        if (vectorDeleteService.vectorBatchDelete(event.documentId(), event.kbId(), List.of())) {
            log.info("已清理文档的向量 | documentId={} | kbId={} | 变更类型={}",
                    event.documentId(), event.kbId(), event.type());
        }
    }
}
