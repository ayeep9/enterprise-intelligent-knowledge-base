package com.enterprise.kb.parse.support;

import com.enterprise.kb.document.service.DocumentParseTaskEnqueuer;
import com.enterprise.kb.parse.config.ParseTaskProperties;
import com.enterprise.kb.parse.service.ParseTaskScheduler;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 【P2-16】上传钩子的落地方：把"文档已创建"转成"解析任务已入队"。
 *
 * <p><b>时序</b>：上传接口（{@code DocumentService#simpleUpload / #completeUpload}）是事务方法，
 * 本实现检测到事务同步激活时会把真正的入队动作注册到 {@code afterCommit}，
 * 保证任务行对消费者线程可见、且入队失败不会污染上传事务
 * （原因见 {@link DocumentParseTaskEnqueuer} 的类注释）。</p>
 *
 * <p><b>不入队的情况</b>：调度总开关关闭（{@code kb.parse.task.enabled=false}），
 * 或文档ID为空。开关关闭时解析完全回到旧链路（人工触发 + 看门狗兜底）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ParseTaskEnqueuerImpl implements DocumentParseTaskEnqueuer {

    private final ParseTaskScheduler scheduler;
    private final ParseTaskProperties properties;

    @Override
    public void enqueueAfterUpload(Long docId, Long kbId) {
        if (!properties.isEnabled() || docId == null) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    enqueueQuietly(docId, kbId);
                }
            });
            return;
        }
        enqueueQuietly(docId, kbId);
    }

    /**
     * 入队并吞掉异常（上传已经成功，解析排队失败不能反向让用户看到失败）。
     *
     * @param docId 文档ID
     * @param kbId  知识库ID
     */
    private void enqueueQuietly(Long docId, Long kbId) {
        try {
            scheduler.enqueue(docId, kbId);
        } catch (Exception ex) {
            log.error("解析任务入队失败（上传结果不受影响；可人工触发解析，或由兜底扫描接管） | docId={} | kbId={} | 原因={}",
                    docId, kbId, ex.getMessage(), ex);
        }
    }
}
