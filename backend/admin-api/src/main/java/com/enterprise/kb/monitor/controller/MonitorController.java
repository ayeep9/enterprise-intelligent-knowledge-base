package com.enterprise.kb.monitor.controller;

import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.monitor.dto.DlStatResponse;
import com.enterprise.kb.monitor.dto.HealthCheckResponse;
import com.enterprise.kb.monitor.dto.MonitorOverviewResponse;
import com.enterprise.kb.monitor.dto.MonitorStatResponse;
import com.enterprise.kb.monitor.dto.ParseStatResponse;

import com.enterprise.kb.monitor.service.MonitorDeadLetterStatService;
import com.enterprise.kb.monitor.service.MonitorHealthService;
import com.enterprise.kb.monitor.service.MonitorOverviewService;
import com.enterprise.kb.monitor.service.MonitorParseStatService;
import com.enterprise.kb.monitor.service.MonitorRetrievalStatService;
import com.enterprise.kb.rag.metrics.RagRetrievalStatResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;

/**
 * 【P2-18】监控指标看板接口（仅管理员）。
 *
 * <p><b>权限</b>：四个接口统一要求权限码 {@code monitor:view}，
 * 该权限码在 {@code db/18-monitor-permission.sql} 中只授予 {@code ROLE_ADMIN}，
 * 因此非管理员访问全部返回 20002。</p>
 *
 * <p><b>为什么这个控制器不加 {@code @AuditLog}</b>：看板是被高频刷新的只读查询
 * （前端会周期刷新状态），埋点会把审计表冲成"访问日志"，反而淹没真正需要追责的写操作。
 * 这与 P2-14/P2-16 已经确立的取舍一致：<b>写接口埋点，读接口不埋点</b>。</p>
 *
 * <p><b>为什么不加限流</b>：统计结果本身有 5 分钟 Redis 缓存，
 * 缓存命中时开销极低；健康探测有 1 秒超时与有界线程池保护。
 * 加限流反而会让"故障时最需要看板的人"被 429 挡住。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag(name = "09-监控看板", description = "全链路健康指标汇总、解析/死信统计、组件连通性探测（仅管理员）")
@RestController
@RequestMapping("/api/monitor")
@RequiredArgsConstructor
public class MonitorController {

    private final MonitorOverviewService overviewService;
    private final MonitorParseStatService parseStatService;
    private final MonitorDeadLetterStatService deadLetterStatService;
    private final MonitorHealthService healthService;

    /** 【P3-01】检索链路统计（近 5 分钟窗口 + 累计） */
    private final MonitorRetrievalStatService retrievalStatService;

    /**
     * 总览看板：五个模块核心指标一次性返回。
     *
     * @return 总览统计（含缓存元信息）
     */
    @Operation(summary = "总览看板",
            description = "知识库 / 解析任务 / 向量死信 / 计数巡检 / 审计 五组核心指标；结果缓存 5 分钟，"
                    + "实时统计失败时返回上次成功结果并标记 stale")
    @PreAuthorize("hasAuthority('monitor:view')")
    @GetMapping("/overview")
    public Result<MonitorStatResponse<MonitorOverviewResponse>> overview() {
        return Result.ok(overviewService.overview());
    }

    /**
     * 解析任务细分统计（支持时间范围）。
     *
     * @param startTime 起始时间（可空，yyyy-MM-dd HH:mm:ss）
     * @param endTime   结束时间（可空）
     * @return 解析统计（含缓存元信息）
     */
    @Operation(summary = "解析任务统计",
            description = "按任务创建时间筛选；成功率分母为范围内已到终态的任务数")
    @PreAuthorize("hasAuthority('monitor:view')")
    @GetMapping("/parse-stat")
    public Result<MonitorStatResponse<ParseStatResponse>> parseStat(
            @RequestParam(required = false)
            @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false)
            @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime) {
        return Result.ok(parseStatService.parseStat(startTime, endTime));
    }

    /**
     * 向量删除死信细分统计（支持时间范围）。
     *
     * @param startTime 起始时间（可空）
     * @param endTime   结束时间（可空）
     * @return 死信统计（含缓存元信息）
     */
    @Operation(summary = "向量死信统计",
            description = "按死信记录创建时间筛选；成功率 = 已成功 / 范围内死信总数")
    @PreAuthorize("hasAuthority('monitor:view')")
    @GetMapping("/dl-stat")
    public Result<MonitorStatResponse<DlStatResponse>> dlStat(
            @RequestParam(required = false)
            @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false)
            @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime) {
        return Result.ok(deadLetterStatService.dlStat(startTime, endTime));
    }

    /**
     * 服务健康探测。
     *
     * @return 各组件连通性（单组件超时/异常不影响其它组件）
     */
    @Operation(summary = "组件健康探测",
            description = "并行探测 MySQL / Redis / MinIO / Milvus，单组件超时 1 秒；"
                    + "部分不可用时整体状态为 DEGRADED，接口本身仍返回 200")
    @PreAuthorize("hasAuthority('monitor:view')")
    @GetMapping("/health-check")
    public Result<HealthCheckResponse> healthCheck() {
        return Result.ok(healthService.check());
    }

    /**
     * 【P3-01】RAG 检索链路统计：QPS、各阶段耗时、权限拦截次数、召回/剔除/上下文分片数。
     *
     * @return 检索统计（近 5 分钟窗口 + 进程累计 + 已暴露指标名）
     */
    @Operation(summary = "检索链路统计",
            description = "近 5 分钟窗口的 QPS / 平均耗时（总耗时与向量、重排、权限过滤三段）/ "
                    + "权限拦截次数 / 召回与剔除分片数，附进程累计值与 Prometheus 指标名；数据来自进程内埋点，不查库不加缓存")
    @PreAuthorize("hasAuthority('monitor:view')")
    @GetMapping("/retrieval-stat")
    public Result<RagRetrievalStatResponse> retrievalStat() {
        return Result.ok(retrievalStatService.retrievalStat());
    }
}
