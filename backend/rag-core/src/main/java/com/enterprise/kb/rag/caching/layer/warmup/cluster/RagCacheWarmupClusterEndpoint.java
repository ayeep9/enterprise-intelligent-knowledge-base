package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.rag.caching.layer.warmup.RagCacheWarmupService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.boot.actuate.endpoint.annotation.Selector;
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 【P3-33】集群预热运维端点：{@code /actuator/cache-warmup-cluster}。
 *
 * <p>与 P3-32 的 {@code /actuator/cache-warmup} 完全独立：那个端点只影响本实例，这个端点把指令广播到集群。</p>
 *
 * <p>示例：</p>
 * <pre>
 * GET  /actuator/cache-warmup-cluster
 * POST /actuator/cache-warmup-cluster/trigger-cluster-warmup?kbId=2&amp;topK=5
 * POST /actuator/cache-warmup-cluster/cancel-cluster-warmup?cmdId=xxx
 * </pre>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
@Endpoint(id = RagCacheWarmupClusterEndpoint.ID)
public class RagCacheWarmupClusterEndpoint {

    /** 端点 ID（暴露路径为 /actuator/cache-warmup-cluster）。 */
    public static final String ID = "cache-warmup-cluster";

    /** 写操作：发起集群预热。 */
    public static final String ACTION_TRIGGER = "trigger-cluster-warmup";

    /** 写操作：取消本机任务。 */
    public static final String ACTION_CANCEL = "cancel-cluster-warmup";

    /** 写操作：重置统计。 */
    public static final String ACTION_RESET = "reset-statistics";

    private final RagCacheWarmupClusterConfigService configService;

    private final RagWarmupClusterPubSubService pubSubService;

    private final RagWarmupClusterDispatchService dispatchService;

    /**
     * 读取配置快照、订阅状态与调度统计。
     *
     * @return JSON 视图
     */
    @ReadOperation
    public Map<String, Object> read() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("prefix", RagCacheWarmupClusterConfigService.PREFIX);
        body.put("config", configService.view());
        body.put("subscriber", pubSubService.status());
        body.put("dispatch", dispatchService.stats());
        body.put("status", "success");
        return body;
    }

    /**
     * 写操作：发起集群预热 / 取消本机任务。
     *
     * @param action     动作
     * @param kbId       发起时的知识库 ID
     * @param topK       召回条数（为空用默认值）
     * @param windowDays 历史窗口天数（可空）
     * @param cmdId      取消时的指令 ID
     * @return JSON 视图
     */
    @WriteOperation
    public Map<String, Object> write(@Selector String action,
                                     @Nullable Long kbId,
                                     @Nullable Integer topK,
                                     @Nullable Integer windowDays,
                                     @Nullable String cmdId) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (ACTION_TRIGGER.equals(action)) {
            if (kbId == null) {
                body.put("status", "fail");
                body.put("reason", "kbId 不能为空");
                return body;
            }
            // 预热条目的 cache key 含 userId，必须用触发者身份，否则真实用户命中不到
            Long operatorId = SecurityUtils.getCurrentUserIdOrNull();
            int effectiveTopK = topK == null || topK <= 0 ? RagCacheWarmupService.DEFAULT_TOP_K : topK;
            Map<String, Object> result = dispatchService.submitClusterWarmup(
                    kbId, operatorId == null ? 0L : operatorId, effectiveTopK, windowDays);
            body.put("operatorUserId", operatorId == null ? 0L : operatorId);
            body.put("result", result);
            body.put("status", result.get("status"));
            body.put("subscriber", pubSubService.status());
            log.info("【P3-33 CACHE-WARMUP-CLUSTER】端点发起集群预热 | kbId={} | 用户={} | 模式={}",
                    kbId, operatorId, result.get("mode"));
            return body;
        }
        if (ACTION_CANCEL.equals(action)) {
            if (cmdId == null) {
                body.put("status", "fail");
                body.put("reason", "cmdId 不能为空");
                return body;
            }
            boolean canceled = dispatchService.cancelLocal(cmdId);
            body.put("status", canceled ? "success" : "fail");
            body.put("canceled", canceled);
            body.put("reason", canceled ? "已取消本机任务（其它实例不回滚）" : "本机无对应任务或已开始执行");
            body.put("dispatch", dispatchService.stats());
            log.info("【P3-33 CACHE-WARMUP-CLUSTER】端点取消本机任务 | cmdId={} | 结果={}", cmdId, canceled);
            return body;
        }
        if (ACTION_RESET.equals(action)) {
            long previousConsumed = pubSubService.resetStatistics();
            long previousClusterSubmit = dispatchService.resetStatistics();
            body.put("status", "success");
            body.put("resetConsumedSuccess", previousConsumed);
            body.put("resetClusterSubmit", previousClusterSubmit);
            body.put("subscriber", pubSubService.status());
            body.put("dispatch", dispatchService.stats());
            log.info("【P3-33 CACHE-WARMUP-CLUSTER】统计已重置 | 消费={} | 集群提交={}",
                    previousConsumed, previousClusterSubmit);
            return body;
        }
        body.put("status", "fail");
        body.put("reason", "仅支持 " + ACTION_TRIGGER + "、" + ACTION_CANCEL + " 与 " + ACTION_RESET);
        body.put("supportedActions", pubSubService.supportedActions());
        return body;
    }
}
