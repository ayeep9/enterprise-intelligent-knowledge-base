package com.enterprise.kb.document.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.enterprise.kb.document.config.DocumentParseRecoveryProperties;
import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.document.store.DocumentParseRuntimeStore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 文档解析崩溃恢复服务：看门狗补偿 + 失败回写 + 重试预算。
 *
 * <p><b>解决什么问题</b>：解析是"异步任务 + 数据库状态"的组合，进程被强杀（容器 kill -9）、
 * 发生 OOM、依赖长时间无响应时，任务来不及回写状态，文档就永久停在「解析中」：
 * 认领条件（{@code ne(status, PARSING)}）会拒绝一切重新解析，用户只能删掉重传。
 * 本服务用"卡死阈值 + 看门狗 + 重试预算"把这类孤儿文档推进到终态。</p>
 *
 * <p><b>三道防线</b></p>
 * <ol>
 *   <li>{@link #handleFailure}：任务内异常统一回写（未达上限 → FAILED；达上限 → 死信 DEAD）；</li>
 *   <li>{@link #recoverStuck()}：看门狗扫描超时仍处于解析中的文档并补偿（带分布式锁）；</li>
 *   <li>{@link #beginAttempt}/{@link #handleSuccess}：尝试计数与运行标记，撑起重试预算与"不误杀"边界。</li>
 * </ol>
 *
 * <p><b>不误杀在途任务（边界校验）</b>：候选文档必须同时满足"更新时间早于阈值"且
 * <b>没有运行标记</b>；只要任务在跑（标记存在）就跳过。反之，若 Redis 不可用，
 * {@link DocumentParseRuntimeStore#isRunning} 保守返回 true，宁可不补偿也不误杀。</p>
 *
 * <p><b>幂等性</b>：补偿动作只做"把 PARSING 改成 FAILED/DEAD"，重复执行结果一致；
 * 即使误判了一个仍在运行的任务，该任务成功落库后仍会把状态改回 SUCCESS（自愈）。</p>
 *
 * <p><b>【P2-16】职责收窄为"兜底对账"</b>：上传产生的解析任务已由
 * {@code ParseTaskScheduler} 统一调度（自带排队/运行/超时/重试/死信的任务态）。
 * 本服务因此只处理<b>没有活跃任务记录</b>的文档（如人工 {@code POST /parse} 触发的解析），
 * 避免与调度器同时驱动同一篇文档。判定逻辑见 {@link ParseTaskOwnershipChecker}。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DocumentParseRecoveryService {

    private final KbDocumentMapper documentMapper;
    private final DocumentParsePersistence persistence;
    private final DocumentParseRuntimeStore runtimeStore;
    private final DocumentParseRecoveryProperties properties;

    /**
     * 【P2-16】解析任务归属判定。
     *
     * <p>新调度器（{@code ParseTaskScheduler}）接管了"上传文档 → 解析"的任务态与重试，
     * 看门狗因此降级为<b>兜底对账</b>：只处理没有活跃任务记录的文档
     * （例如仍由 {@code POST /api/documents/{id}/parse} 人工触发的解析）。
     * 这样既保留了旧链路的崩溃恢复能力，又不会出现"调度器正在重试、看门狗却判它失败"的双驱动冲突。</p>
     */
    private final ParseTaskOwnershipChecker taskOwnershipChecker;

    // ==================================================================
    // 1) 任务开始的快照与尝试计数
    // ==================================================================

    /**
     * 记录一次解析尝试：尝试次数 +1，并写入运行标记（看门狗据此不误杀在途任务）。
     *
     * <p>调用点必须在"认领成功之后"，保证计数与真实的解析尝试一一对应。</p>
     *
     * @param documentId 文档ID
     * @return 本次是第几次尝试
     */
    public int beginAttempt(Long documentId) {
        int attempt = runtimeStore.beginAttempt(documentId, runningMarkerTtl());
        log.info("解析尝试开始 | documentId={} | 第 {} 次尝试 | 运行标记TTL={}分钟",
                documentId, attempt, properties.runningMarkerTtlMinutes());
        return attempt;
    }

    /**
     * 解析成功：清除运行标记并归还重试预算（下次失败重新从第 1 次计数）。
     *
     * @param documentId 文档ID
     */
    public void handleSuccess(Long documentId) {
        runtimeStore.clearRunning(documentId);
        runtimeStore.clearAttempts(documentId);
    }

    // ==================================================================
    // 2) 失败回写（任务内异常与看门狗补偿共用同一决策点）
    // ==================================================================

    /**
     * 回写解析失败：未达最大尝试次数记为 FAILED，达到上限则进入死信 DEAD。
     *
     * <p>死信语义：不再期待自动恢复，必须在界面上人工「重置重试」后才继续。</p>
     *
     * @param documentId 文档ID
     * @param message    失败原因
     */
    public void handleFailure(Long documentId, String message) {
        runtimeStore.clearRunning(documentId);
        int attempts = Math.max(runtimeStore.attempts(documentId), 1);
        if (attempts >= Math.max(1, properties.getMaxAttempts())) {
            persistence.markDead(documentId, deadMessage(message, attempts));
            log.error("文档解析进入死信（已达最大尝试次数） | documentId={} | 尝试次数={} | 原因={}",
                    documentId, attempts, message);
            return;
        }
        persistence.markFailed(documentId, message);
    }

    /**
     * 清空该文档的运行态（人工重置时调用）。
     *
     * @param documentId 文档ID
     */
    public void resetRuntimeState(Long documentId) {
        runtimeStore.clearRunning(documentId);
        runtimeStore.clearAttempts(documentId);
    }

    /**
     * 只清除运行标记（任务结束时的兜底清理）。
     *
     * <p>刻意不碰尝试计数：计数要留给失败回写判定是否进入死信，
     * 由 {@link #handleSuccess}（成功则归还预算）与 {@link #handleFailure}（失败则保留）负责。</p>
     *
     * @param documentId 文档ID
     */
    public void clearRunningMarker(Long documentId) {
        runtimeStore.clearRunning(documentId);
    }

    // ==================================================================
    // 3) 看门狗补偿
    // ==================================================================

    /**
     * 看门狗定时入口（定时触发，也可由运维手动触发同名方法）。
     *
     * <p>首次延迟一个扫描间隔：避免应用刚启动、上一批任务还在恢复时立刻开扫。</p>
     */
    @Scheduled(fixedDelayString = "${kb.parse.recovery.scan-interval-ms:60000}",
            initialDelayString = "${kb.parse.recovery.scan-interval-ms:60000}")
    public void watchStuckDocuments() {
        if (!properties.isWatchdogEnabled()) {
            return;
        }
        try {
            int recovered = recoverStuck();
            if (recovered > 0) {
                log.warn("看门狗补偿完成 | 本轮补偿文档数={}", recovered);
            }
        } catch (Exception ex) {
            // 定时任务绝不能把异常抛出去：一次失败不能影响后续轮次
            log.error("看门狗补偿执行异常（本轮跳过） | 原因={}", ex.getMessage(), ex);
        }
    }

    /**
     * 扫描并补偿卡死文档（带分布式锁，可被单测直接调用）。
     *
     * @return 本轮实际补偿的文档数
     */
    public int recoverStuck() {
        Duration lockTtl = Duration.ofSeconds(Math.max(5L, properties.getLockTtlSeconds()));
        Optional<String> token = runtimeStore.tryLockWatchdogScan(lockTtl);
        if (token.isEmpty()) {
            log.debug("未取得看门狗扫描锁（其它实例正在扫描或 Redis 不可用），本轮跳过");
            return 0;
        }
        try {
            return recoverStuckLocked();
        } finally {
            runtimeStore.releaseWatchdogLock(token.get());
        }
    }

    /**
     * 持锁后的实际补偿逻辑。
     *
     * @return 补偿条数
     */
    private int recoverStuckLocked() {
        LocalDateTime deadline = LocalDateTime.now().minusMinutes(Math.max(1, properties.getStuckTimeoutMinutes()));
        Page<KbDocument> page = documentMapper.selectPage(
                new Page<>(1, Math.max(1, properties.getScanBatchSize())),
                Wrappers.<KbDocument>lambdaQuery()
                        .eq(KbDocument::getStatus, KbDocument.STATUS_PARSING)
                        .lt(KbDocument::getUpdateTime, deadline)
                        .orderByAsc(KbDocument::getUpdateTime));

        List<KbDocument> candidates = page.getRecords();
        if (candidates.isEmpty()) {
            return 0;
        }

        int recovered = 0;
        int skipped = 0;
        int ownedByScheduler = 0;
        for (KbDocument candidate : candidates) {
            // 【P2-16 三重防护之三】已被解析任务调度器接管的文档不由看门狗处置：
            // 调度器自己有超时判定、退避重试与死信流转（任务锁 + 数据库原子抢占保证不重复执行）。
            // 看门狗若同时介入，就会出现两套逻辑同时改写同一文档状态的双驱动冲突。
            if (taskOwnershipChecker.isSchedulerEnabled() && taskOwnershipChecker.hasActiveTask(candidate.getId())) {
                ownedByScheduler++;
                log.debug("看门狗跳过由解析任务调度器接管的文档 | documentId={}", candidate.getId());
                continue;
            }
            // 边界校验：任务仍在运行（运行标记存在）时绝不补偿
            if (runtimeStore.isRunning(candidate.getId())) {
                skipped++;
                log.info("看门狗跳过仍在运行的任务 | documentId={} | 状态更新时间={}",
                        candidate.getId(), candidate.getUpdateTime());
                continue;
            }
            String message = String.format(
                    "解析任务中断（进程退出或长时间无响应），已由看门狗补偿；原状态停留在「解析中」超过 %d 分钟",
                    properties.getStuckTimeoutMinutes());
            handleFailure(candidate.getId(), message);
            recovered++;
            log.warn("看门狗补偿卡死文档 | documentId={} | kbId={} | 卡死起始={}",
                    candidate.getId(), candidate.getKbId(), candidate.getUpdateTime());
        }
        if (skipped > 0 || ownedByScheduler > 0) {
            log.info("看门狗本轮扫描 | 候选={} | 补偿={} | 跳过(运行中)={} | 跳过(调度器接管)={}",
                    candidates.size(), recovered, skipped, ownedByScheduler);
        }
        return recovered;
    }

    /**
     * 运行标记 TTL。
     *
     * @return 有效期
     */
    private Duration runningMarkerTtl() {
        return Duration.ofMinutes(Math.max(1, properties.runningMarkerTtlMinutes()));
    }

    /**
     * 组装死信原因文案。
     *
     * @param message  原始失败原因
     * @param attempts 尝试次数
     * @return 死信原因
     */
    private String deadMessage(String message, int attempts) {
        return String.format("已达最大解析尝试次数 %d 次，进入死信，请在列表中点击「重置重试」；最后一次失败原因：%s",
                attempts, message);
    }
}
