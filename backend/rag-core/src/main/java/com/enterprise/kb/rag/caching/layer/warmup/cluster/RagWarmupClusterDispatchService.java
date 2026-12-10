package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import com.enterprise.kb.rag.caching.layer.warmup.CacheWarmupTask;
import com.enterprise.kb.rag.caching.layer.warmup.WarmupReportHint;
import com.enterprise.kb.rag.caching.layer.warmup.RagCacheWarmupService;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 【P3-33】集群预热调度入口。
 *
 * <p>对外只暴露 {@link #submitClusterWarmup}：一次调用决定"走集群广播"还是"退回本地单实例预热"。
 * 原有 {@link RagCacheWarmupService#submitWarmup} 保持不动，旧调用方行为完全不变。</p>
 *
 * <p>为什么发布成功后不在本机直接执行：Redis Pub/Sub 会把消息投递给<b>所有</b>订阅者，包括发布者自己。
 * 若这里再直接执行一次，本机就会跑两遍。因此本地执行统一由订阅回调解触发，用
 * {@code allowSelfExecute} 控制"本机要不要执行自己发的指令"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class RagWarmupClusterDispatchService {

    /** 调度模式：集群广播。 */
    public static final String MODE_CLUSTER = "cluster";

    /** 调度模式：退回本地单实例预热。 */
    public static final String MODE_LOCAL_FALLBACK = "local-fallback";

    /** 调度结果：成功。 */
    public static final String STATUS_SUCCESS = "success";

    /** 调度结果：失败。 */
    public static final String STATUS_FAIL = "fail";

    private final RagCacheWarmupClusterConfigService configService;

    private final RagWarmupClusterPubSubService pubSubService;

    private final RagCacheWarmupService warmupService;

    /** 【P3-35】报表服务（安全上下文构建失败时写 FAIL 快照；缺省则只打日志）。 */
    @Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<RagWarmupReportService> reportProvider;

    @Autowired(required = false)
    private RagRetrievalMetrics metrics;

    /** cmdId -> 本机预热任务 ID（供 cancel-cluster-warmup 使用）。 */
    private final Map<String, String> localTasks = new ConcurrentHashMap<>();

    private final AtomicLong clusterSubmitCount = new AtomicLong();

    private final AtomicLong fallbackCount = new AtomicLong();

    private final AtomicLong publishFailCount = new AtomicLong();

    public RagWarmupClusterDispatchService(RagCacheWarmupClusterConfigService configService,
                                           RagWarmupClusterPubSubService pubSubService,
                                           RagCacheWarmupService warmupService) {
        this.configService = configService;
        this.pubSubService = pubSubService;
        this.warmupService = warmupService;
    }

    /**
     * 提交一次集群预热。
     *
     * <p>开关关闭、或广播发布失败时，自动退回本地单实例预热——调用方永远拿得到"至少本机预热了"的结果，
     * 不会因为集群组件异常而整体失败。</p>
     *
     * @param kbId        知识库
     * @param userId      触发者（缓存 key 归属）
     * @param topK        召回条数
     * @param windowDays  历史窗口天数（null=默认）
     * @return 调度视图
     */
    public Map<String, Object> submitClusterWarmup(Long kbId, Long userId, int topK, Integer windowDays) {
        Map<String, Object> body = new LinkedHashMap<>();
        RagCacheWarmupClusterConfig config = configService.current();
        if (kbId == null) {
            body.put("status", STATUS_FAIL);
            body.put("reason", "kbId 不能为空");
            return body;
        }
        if (!config.enabled()) {
            fallbackCount.incrementAndGet();
            CacheWarmupTask task = warmupService.submitWarmup(kbId, userId, topK, windowDays);
            body.put("status", CacheWarmupTask.STATUS_FAIL.equals(task.status()) ? STATUS_FAIL : STATUS_SUCCESS);
            body.put("mode", MODE_LOCAL_FALLBACK);
            body.put("reason", "集群调度未启用，已降级为本地单实例预热");
            body.put("task", task.toView());
            log.info("【P3-33 CACHE-WARMUP-CLUSTER】集群调度未启用，降级本地预热 | kbId={} | taskId={} | 状态={}",
                    kbId, task.taskId(), task.status());
            return body;
        }
        WarmupClusterCmd cmd = WarmupClusterCmd.of(kbId, userId, topK, windowDays,
                config.msgExpireSec(), pubSubService.currentTraceId(), pubSubService.instanceId());
        boolean published = pubSubService.publish(cmd);
        if (!published) {
            publishFailCount.incrementAndGet();
            fallbackCount.incrementAndGet();
            CacheWarmupTask task = warmupService.submitWarmup(kbId, userId, topK, windowDays);
            body.put("status", CacheWarmupTask.STATUS_FAIL.equals(task.status()) ? STATUS_FAIL : STATUS_SUCCESS);
            body.put("mode", MODE_LOCAL_FALLBACK);
            body.put("reason", "广播发布失败，已降级为本地单实例预热");
            body.put("cmd", cmd.view());
            body.put("task", task.toView());
            log.warn("【P3-33 CACHE-WARMUP-CLUSTER】广播发布失败，降级本地预热 | kbId={} | cmdId={}",
                    kbId, cmd.cmdId());
            return body;
        }
        clusterSubmitCount.incrementAndGet();
        body.put("status", STATUS_SUCCESS);
        body.put("mode", MODE_CLUSTER);
        body.put("reason", config.allowSelfExecute()
                ? "指令已广播，各在线实例（含本机）将独立执行预热"
                : "指令已广播，本机按配置不执行预热");
        body.put("cmd", cmd.view());
        log.info("【P3-33 CACHE-WARMUP-CLUSTER】集群预热指令已发布 | {} | 通道={} | 本机执行={}",
                cmd.summary(), config.channelName(), config.allowSelfExecute());
        return body;
    }

    /**
     * 订阅端收到指令后的本地执行入口（由 {@link RagWarmupClusterPubSubService} 调用）。
     *
     * @param cmd 指令
     * @return 本机预热任务；拒绝时为 null
     */
    public CacheWarmupTask executeLocal(WarmupClusterCmd cmd) {
        if (cmd == null || cmd.kbId() == null) {
            return null;
        }
        try {
            // 【P3-34】把集群指令 ID 贯穿到任务，报表才能按 cmdId 汇总各实例结果。
            // 通过线程上下文传递而不是改调用签名：4 参 submitWarmup 的调用契约保持不变，
            // 预热服务在任务创建那一刻取走 cmdId，避免任务已提交后才绑定造成 RUNNING 快照串号。
            WarmupReportHint.bind(cmd.cmdId());
            CacheWarmupTask task = warmupService.submitWarmup(cmd.kbId(), cmd.triggerUserId(),
                    cmd.topK(), cmd.windowDays());
            if (task == null) {
                return null;
            }
            localTasks.put(cmd.cmdId(), task.taskId());
            log.info("【P3-33 CACHE-WARMUP-CLUSTER】收到集群指令，本机开始预热 | {} | 任务={} | 状态={}",
                    cmd.summary(), task.taskId(), task.status());
            return task;
        } catch (RuntimeException ex) {
            log.warn("【P3-33 CACHE-WARMUP-CLUSTER】本机执行集群指令失败（忽略） | {} | 原因={}",
                    cmd.summary(), ex.getMessage());
            return null;
        } finally {
            // 指令 ID 只对本次提交有效，避免遗留在监听线程上污染下一条指令
            WarmupReportHint.clear();
        }
    }

    /**
     * 取消本机待执行/执行中的任务（已分发到其它实例的指令不回滚）。
     *
     * @param cmdId 指令 ID
     * @return true=已取消
     */
    public boolean cancelLocal(String cmdId) {
        if (cmdId == null) {
            return false;
        }
        String taskId = localTasks.get(cmdId);
        if (taskId == null) {
            return false;
        }
        boolean canceled = warmupService.cancel(taskId);
        if (canceled) {
            localTasks.remove(cmdId);
            log.info("【P3-33 CACHE-WARMUP-CLUSTER】本机预热任务已取消 | cmdId={} | taskId={}", cmdId, taskId);
        }
        return canceled;
    }

    /**
     * 调度统计视图。
     *
     * @return 有序字段
     */
    /**
     * 【P3-35】安全上下文构建失败时补一条 FAIL 报表，避免运维看到"指令发出去了但没有任何实例结果"。
     *
     * @param cmd    指令
     * @param reason 失败原因（user_not_found / user_disabled / fail）
     */
    public void recordSecurityFailure(WarmupClusterCmd cmd, String reason) {
        writeSecurityFailure(cmd, reason, WarmupSecurityResult.fromCode(reason));
    }

    /**
     * 【P3-36】按枚举记录安全失败，报表里同时带上标准化的安全结果。
     *
     * <p>保留上面的字符串重载是为了不打断 P3-35 的调用点与存量单测（它们按
     * {@code RagWarmupSecurityService.BUILD_*} 字符串断言）；本方法供订阅回调的枚举链路使用。</p>
     *
     * @param cmd    指令
     * @param result 安全结果
     */
    public void recordSecurityFailure(WarmupClusterCmd cmd, WarmupSecurityResult result) {
        WarmupSecurityResult safe = result == null ? WarmupSecurityResult.BUILD_EXCEPTION : result;
        writeSecurityFailure(cmd, safe.code(), safe);
    }

    private void writeSecurityFailure(WarmupClusterCmd cmd, String reason, WarmupSecurityResult result) {
        if (cmd == null) {
            return;
        }
        RagWarmupReportService reports = reportProvider == null ? null : reportProvider.getIfAvailable();
        if (reports == null || !reports.enabled()) {
            log.warn("【P3-35 CACHE-WARMUP-SECURITY】安全上下文构建失败，且报表未开启，本次不落快照 | {} | 原因={}",
                    cmd.summary(), reason);
            return;
        }
        try {
            WarmupInstanceReport report = new WarmupInstanceReport(
                    cmd.cmdId(), reports.instanceId(), cmd.kbId(), cmd.triggerUserId(),
                    WarmupInstanceReport.STATE_FAIL, 0, 0, 0, 0, 0,
                    cmd.submitTime(), 0L, System.currentTimeMillis(), 0L,
                    List.of("安全上下文构建失败：" + reason), cmd.traceId(), result);
            reports.saveInstanceReport(report);
            // 【P3-36】被安全闸门拦下的失败快照同样计入安全结果分布，保证报表与指标口径一致。
            if (metrics != null) {
                metrics.recordCacheWarmupReportSecurityResult(result.name());
            }
            log.warn("【P3-35 CACHE-WARMUP-SECURITY】安全上下文构建失败，已写入 FAIL 报表 | {} | 原因={}",
                    cmd.summary(), reason);
        } catch (RuntimeException ex) {
            log.warn("【P3-35 CACHE-WARMUP-SECURITY】写 FAIL 报表异常（忽略） | 原因={}", ex.getMessage());
        }
    }

    public Map<String, Object> stats() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("clusterSubmitCount", clusterSubmitCount.get());
        body.put("fallbackCount", fallbackCount.get());
        body.put("publishFailCount", publishFailCount.get());
        body.put("localTaskCount", localTasks.size());
        return body;
    }

    /**
     * 重置调度统计。
     *
     * @return 重置前集群提交数
     */
    public long resetStatistics() {
        long previous = clusterSubmitCount.getAndSet(0L);
        fallbackCount.set(0L);
        publishFailCount.set(0L);
        return previous;
    }

    /**
     * 埋点：记录一次发布结果（供订阅/发布服务复用）。
     *
     * @param status success / fail
     */
    void recordPublish(String status) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordCacheWarmupClusterPublish(status);
        } catch (RuntimeException ex) {
            log.warn("【P3-33 CACHE-WARMUP-CLUSTER】发布埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }
}
