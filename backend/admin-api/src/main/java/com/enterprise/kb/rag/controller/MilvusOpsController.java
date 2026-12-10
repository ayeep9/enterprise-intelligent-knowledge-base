package com.enterprise.kb.rag.controller;

import com.enterprise.kb.audit.annotation.AuditLog;
import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.rag.service.MilvusResetTaskService;
import com.enterprise.kb.vector.alert.MilvusAlertPublisher;
import com.enterprise.kb.vector.config.MilvusClientProvider;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 【P6-03 任务 2.2】Milvus 客户端运维视图；【P6-04 任务 4.2】补充冷却队列清空与手动重置。
 *
 * <p><b>为什么只读也要限管理员</b>：这份视图会暴露主机、集合名、冷却原因与销毁失败次数，
 * 属于基础设施拓扑信息；P4-04/P5-02 已确立"能看监控"与"能看依赖细节"要分开，
 * 这里沿用 {@code rag:vector:rebuild}（仅 ROLE_ADMIN，见 {@code db/36}）。</p>
 *
 * <p><b>为什么运维写操作要记审计</b>：清冷却队列、重置客户端都会改变故障现场，
 * 事后排查（"为什么告警没了"）必须能回答"谁在什么时候动过"。
 * 这里用 {@code @AuditLog}：切面会把入参（reason）与返回值（before/after 状态快照）
 * 一并落到 {@code sys_operation_audit_log}，不需要再手写一次审计。</p>
 *
 * <p><b>为什么不返回连接对象</b>：只回状态摘要（正常/冷却/销毁、冷却倒计时、队列深度），
 * 避免把 SDK 内部句柄、密钥或异常栈直接暴露到 HTTP 层。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag(name = "19-Milvus 客户端运维", description = "客户端状态、冷却队列、恢复窗口、手动重置（仅管理员）")
@Slf4j
@Validated
@RestController
@RequestMapping("/api/rag/vector/milvus")
public class MilvusOpsController {

    /** 状态视图里最多展示多少条冷却队列记录（避免响应体过大）。 */
    private static final int COOLDOWN_SNAPSHOT_LIMIT = 20;

    /** Milvus 客户端提供者（未装配时返回明确提示而不是 500）。 */
    @Autowired(required = false)
    private MilvusClientProvider milvusClientProvider;

    /** 告警出口（可选）：静默状态属于告警侧信息，状态接口一并给出。 */
    @Autowired(required = false)
    private MilvusAlertPublisher alertPublisher;

    /** 【P6-05】异步重置任务（接口立即返回，重建与探活在后台线程）。 */
    @Autowired(required = false)
    private MilvusResetTaskService resetTaskService;

    /**
     * 客户端总览：状态、冷却倒计时、销毁队列深度、恢复窗口与告警静默。
     *
     * @return 状态摘要
     */
    @Operation(summary = "Milvus 客户端状态",
            description = "返回状态（INIT/NORMAL/COOLDOWN/DESTROYED/DESTROY_FAILED）、冷却剩余、连续失败、离线时长、"
                    + "恢复窗口、冷却队列深度/溢出、告警静默维度")
    @GetMapping("/status")
    @PreAuthorize("hasAuthority('rag:vector:rebuild')")
    public Result<Map<String, Object>> status() {
        if (milvusClientProvider == null) {
            return Result.ok("Milvus 客户端未装配", Map.of("assembled", false));
        }
        Map<String, Object> view = new LinkedHashMap<>(milvusClientProvider.stats());
        view.put("assembled", true);
        view.put("instanceCount", milvusClientProvider.peek() == null ? 0 : 1);
        view.put("instanceId", milvusClientProvider.instanceId());
        view.put("sustainedOffline", milvusClientProvider.sustainedOffline());
        view.put("destroyQueueDepth", milvusClientProvider.destroyQueueDepth());
        view.put("destroyMaxConcurrent", milvusClientProvider.destroyMaxConcurrent());
        // 【P6-04】队列"长度"与"容量/溢出"分开给：运维先看是否溢出，再看历史上限
        view.put("cooldownQueueLength", milvusClientProvider.cooldownQueueDepth());
        view.put("cooldownQueue", limitCooldownQueue(milvusClientProvider.cooldownQueueSnapshot()));
        // 【P6-05】预热保护现场：预热期内告警被抑制，运维必须能看到"为什么当前没告警"
        view.put("warmupActive", milvusClientProvider.inWarmup());
        view.put("warmupRemainingMs", milvusClientProvider.warmupRemainingMs());
        view.put("warmupSlowCallCount", milvusClientProvider.warmupSlowCalls());
        view.put("lastCloseSource", milvusClientProvider.lastCloseSource());
        // 【P6-07 D14】销毁来源：冷却到期的 DESTROYED 与人工 reset 的 DESTROYED 必须能区分
        view.put("destroySource", milvusClientProvider.currentDestroySource());
        // 【P6-07 D20】Proxy 就绪状态：未就绪的失败不计冷却，运维要能看到"为什么没进冷却"
        view.put("proxyReady", milvusClientProvider.proxyReady());
        Map<String, Object> alert = alertPublisher == null
                ? Map.of("silenceWindowMs", milvusClientProvider.stats()
                        .getOrDefault("alertSilenceWindowMs", 0L))
                : alertPublisher.silenceSnapshot();
        view.put("alertSilence", alert);
        return Result.ok(view);
    }

    /**
     * 实例清单：当前只维护单例客户端，因此列表最多一条；冷却与待销毁信息以列表形式给出，
     * 便于前端/脚本按数组消费，未来多实例也不需要改契约。
     *
     * @return 实例列表 + 冷却队列 + 待销毁实例
     */
    @Operation(summary = "Milvus 实例清单",
            description = "返回 instances（实例状态）、cooldownQueue（冷却中的实例）、pendingDestroy（待销毁数量）、recoverWindow")
    @GetMapping("/instances")
    @PreAuthorize("hasAuthority('rag:vector:rebuild')")
    public Result<Map<String, Object>> instances() {
        if (milvusClientProvider == null) {
            return Result.ok("Milvus 客户端未装配", Map.of("assembled", false));
        }
        Map<String, Object> instance = new LinkedHashMap<>();
        instance.put("name", "milvus-client");
        instance.put("instanceId", milvusClientProvider.instanceId());
        instance.put("state", milvusClientProvider.clientState());
        instance.put("stateCode", milvusClientProvider.clientStateCode());
        instance.put("initialized", milvusClientProvider.peek() != null);
        instance.put("cooldownRemainingMs", milvusClientProvider.cooldownRemainingMs());
        instance.put("failureStreak", milvusClientProvider.failureStreak());
        instance.put("offlineSeconds", milvusClientProvider.offlineSeconds());
        instance.put("destroySource", milvusClientProvider.currentDestroySource());
        instance.put("proxyReady", milvusClientProvider.proxyReady());
        List<Map<String, Object>> instances = new ArrayList<>();
        instances.add(instance);

        // 冷却队列：当前只有单例，冷却中即一条；后续多实例时这里天然支持多条
        List<Map<String, Object>> cooldownQueue = new ArrayList<>();
        if (milvusClientProvider.cooldownRemainingMs() > 0) {
            cooldownQueue.add(instance);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("assembled", true);
        data.put("instances", instances);
        data.put("cooldownQueue", cooldownQueue);
        data.put("pendingDestroy", milvusClientProvider.destroyQueueDepth());
        data.put("recoverWindowActive", milvusClientProvider.inRecoverWindow());
        data.put("recoverWindowRemainingMs", milvusClientProvider.recoverWindowRemainingMs());
        data.put("warmupActive", milvusClientProvider.inWarmup());
        instance.put("warmupActive", milvusClientProvider.inWarmup());
        instance.put("warmupRemainingMs", milvusClientProvider.warmupRemainingMs());
        return Result.ok(data);
    }

    /**
     * 【P6-04】清空冷却队列（只清排障现场，不动冷却窗口）。
     *
     * @param reason 操作原因（写审计）
     * @return 清理结果
     */
    @Operation(summary = "清空 Milvus 冷却队列", description = "仅清空有界排障队列，不改变当前状态与冷却窗口；写审计")
    @PostMapping("/cooldown/clear")
    @PreAuthorize("hasAuthority('rag:vector:rebuild')")
    @AuditLog(module = "VECTOR", action = "MILVUS_COOLDOWN_QUEUE_CLEAR")
    public Result<Map<String, Object>> clearCooldownQueue(
            @RequestParam(value = "reason", required = false, defaultValue = "manual") String reason) {
        if (milvusClientProvider == null) {
            return Result.ok("Milvus 客户端未装配", Map.of("assembled", false));
        }
        int cleared = milvusClientProvider.clearCooldownQueue(reason);
        if (alertPublisher != null) {
            alertPublisher.clearSilence();
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("cleared", cleared);
        data.put("reason", reason);
        data.put("state", milvusClientProvider.clientState());
        return Result.ok("冷却队列已清空：" + cleared + " 条", data);
    }

    /**
     * 【P6-04】手动重置客户端状态：关窗、清冷却、销毁旧客户端，并记录前后状态。
     *
     * <p>重置后下一次调用会重新懒初始化；若 Milvus 仍然不可用，会正常进入冷却，
     * 因此这个接口不会"把故障重置没了"，只是让运维可以立刻重试而不必等冷却到期。</p>
     *
     * @param reason 操作原因（写审计）
     * @return 变更前后状态
     */
    @Operation(summary = "手动重置 Milvus 客户端（异步）",
            description = "立即返回 taskId，后台线程销毁旧客户端并短超时探活；不再让第一个业务请求串行等 3×rpcTimeout。"
                    + "任务仅内存保存，重启丢弃；用 /reset/task/{taskId} 查询结果")
    @PostMapping("/reset")
    @PreAuthorize("hasAuthority('rag:vector:rebuild')")
    @AuditLog(module = "VECTOR", action = "MILVUS_CLIENT_MANUAL_RESET")
    public Result<Map<String, Object>> reset(
            @RequestParam(value = "reason", required = false, defaultValue = "manual") String reason) {
        if (milvusClientProvider == null) {
            return Result.ok("Milvus 客户端未装配", Map.of("assembled", false));
        }
        if (resetTaskService == null) {
            return Result.fail(ResultCode.SYSTEM_ERROR, "异步重置组件未装配，请检查部署");
        }
        if (alertPublisher != null) {
            alertPublisher.clearSilence();
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("reason", reason);
        data.put("mode", "async");
        data.putAll(resetTaskService.submitAsync(reason));
        return Result.ok("已提交异步重置任务", data);
    }

    /**
     * 【P6-05 任务 3.1】查询异步重置任务状态。
     *
     * @param taskId 任务 ID
     * @return 任务状态与探测结果
     */
    @Operation(summary = "查询 Milvus 重置任务", description = "返回任务状态、探测结果、失败原因与耗时（仅管理员）")
    @GetMapping("/reset/task/{taskId}")
    @PreAuthorize("hasAuthority('rag:vector:rebuild')")
    public Result<Map<String, Object>> resetTask(@PathVariable("taskId") String taskId) {
        if (resetTaskService == null) {
            return Result.fail(ResultCode.SYSTEM_ERROR, "异步重置组件未装配，请检查部署");
        }
        return resetTaskService.find(taskId)
                .<Result<Map<String, Object>>>map(Result::ok)
                .orElseGet(() -> Result.fail(ResultCode.RESOURCE_NOT_FOUND,
                        "重置任务不存在或已被回收（任务仅内存保存，服务重启会丢弃）"));
    }

    /**
     * 【P6-05 任务 3.1】最近重置任务列表，便于排障时确认"上一次是谁点的、成没成"。
     *
     * @param limit 条数（默认 10）
     * @return 任务列表
     */
    @Operation(summary = "最近 Milvus 重置任务", description = "按提交时间倒序返回，最多 32 条（仅管理员）")
    @GetMapping("/reset/tasks")
    @PreAuthorize("hasAuthority('rag:vector:rebuild')")
    public Result<List<Map<String, Object>>> resetTasks(
            @RequestParam(value = "limit", required = false, defaultValue = "10") int limit) {
        if (resetTaskService == null) {
            return Result.fail(ResultCode.SYSTEM_ERROR, "异步重置组件未装配，请检查部署");
        }
        return Result.ok(resetTaskService.recent(limit));
    }

    /**
     * 截断冷却队列快照，避免响应体随容量上限膨胀。
     *
     * @param snapshot 全量快照
     * @return 截断后的列表
     */
    private List<Map<String, Object>> limitCooldownQueue(List<Map<String, Object>> snapshot) {
        if (snapshot == null || snapshot.size() <= COOLDOWN_SNAPSHOT_LIMIT) {
            return snapshot;
        }
        return new ArrayList<>(snapshot.subList(0, COOLDOWN_SNAPSHOT_LIMIT));
    }
}
