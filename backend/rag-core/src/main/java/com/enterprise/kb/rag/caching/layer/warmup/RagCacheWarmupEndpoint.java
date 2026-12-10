package com.enterprise.kb.rag.caching.layer.warmup;

import com.enterprise.kb.common.security.SecurityUtils;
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
 * 【P3-32】L1 预热运维端点：{@code /actuator/cache-warmup}。
 *
 * <p>只读操作返回配置快照 + 线程池状态 + 活跃/历史任务；写操作支持手动触发与取消。
 * 预热<b>不会</b>由知识库变更自动触发，必须由上层显式调用，避免无控自动预热打满检索资源。</p>
 *
 * <p>示例：</p>
 * <pre>
 * GET  /actuator/cache-warmup
 * POST /actuator/cache-warmup/trigger-warmup?kbId=2
 * POST /actuator/cache-warmup/cancel-warmup?taskId=xxx
 * </pre>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
@Endpoint(id = RagCacheWarmupEndpoint.ID)
public class RagCacheWarmupEndpoint {

    /** 端点 ID（暴露路径为 /actuator/cache-warmup）。 */
    public static final String ID = "cache-warmup";

    /** 写操作：触发预热。 */
    public static final String ACTION_TRIGGER = "trigger-warmup";

    /** 写操作：取消预热。 */
    public static final String ACTION_CANCEL = "cancel-warmup";

    private final RagCacheWarmupConfigService configService;
    private final RagCacheWarmupService warmupService;

    /**
     * 读取当前配置快照、线程池运行时与任务列表。
     *
     * @return JSON 视图
     */
    @ReadOperation
    public Map<String, Object> read() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("prefix", RagCacheWarmupConfigService.PREFIX);
        body.put("config", configService.view());
        body.put("runtime", warmupService.snapshot());
        body.put("status", "success");
        return body;
    }

    /**
     * 写操作：触发或取消一个预热任务。
     *
     * @param action 动作（trigger-warmup / cancel-warmup）
     * @param kbId   触发时的知识库 ID
     * @param taskId 取消时的任务 ID
     * @return JSON 视图
     */
    @WriteOperation
    public Map<String, Object> write(@Selector String action,
                                     @Nullable Long kbId,
                                     @Nullable String taskId) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (ACTION_TRIGGER.equals(action)) {
            if (kbId == null) {
                body.put("status", "fail");
                body.put("reason", "kbId 不能为空");
                return body;
            }
            // 缓存 key 的组成部分含 userId，必须用"触发者"的身份预热，否则预热出来的条目
            // 归属 userId=0，真实用户请求永远命中不到
            Long operatorId = SecurityUtils.getCurrentUserIdOrNull();
            CacheWarmupTask task = warmupService.submitWarmup(kbId, operatorId == null ? 0L : operatorId,
                    RagCacheWarmupService.DEFAULT_TOP_K, null);
            body.put("status", CacheWarmupTask.STATUS_FAIL.equals(task.status()) ? "fail" : "success");
            body.put("userId", operatorId == null ? 0L : operatorId);
            body.put("task", task.toView());
            body.put("runtime", warmupService.snapshot());
            log.info("【P3-32 CACHE-WARMUP】端点触发预热 | kbId={} | taskId={} | 状态={}",
                    kbId, task.taskId(), task.status());
            return body;
        }
        if (ACTION_CANCEL.equals(action)) {
            if (taskId == null) {
                body.put("status", "fail");
                body.put("reason", "taskId 不能为空");
                return body;
            }
            boolean canceled = warmupService.cancel(taskId);
            body.put("status", canceled ? "success" : "fail");
            body.put("canceled", canceled);
            body.put("reason", canceled ? "已取消" : "任务不存在或已开始执行");
            body.put("runtime", warmupService.snapshot());
            log.info("【P3-32 CACHE-WARMUP】端点取消预热 | taskId={} | 结果={}", taskId, canceled);
            return body;
        }
        body.put("status", "fail");
        body.put("reason", "仅支持 " + ACTION_TRIGGER + " 与 " + ACTION_CANCEL);
        return body;
    }
}
