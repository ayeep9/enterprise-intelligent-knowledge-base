package com.enterprise.kb.rag.controller;

import com.enterprise.kb.audit.dto.AuditRecordContext;
import com.enterprise.kb.audit.service.OperationAuditService;
import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.rag.dto.RagSlowQueryQuery;
import com.enterprise.kb.rag.dto.RagSlowQueryStatResponse;
import com.enterprise.kb.rag.service.RagSlowQueryStatService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 【P3-14】慢查询统计接口（内存聚合 + 单知识库阈值覆盖）。
 *
 * <p><b>权限</b>：复用既有管理员监控权限 {@code monitor:view}（<b>不新增权限码</b>）；
 * 阈值写操作写审计（模块 {@code RETRIEVAL}、动作 {@code RAG_SLOW_QUERY_THRESHOLD_UPDATE}）。</p>
 *
 * <p><b>存储</b>：统计只读进程内环形缓冲与 5 分钟窗口快照；
 * 单库阈值覆盖写 Redis {@code kb:rag:slow:cfg:{kbId}}（<b>不新增表/无 DDL</b>）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Tag(name = "20-RAG 慢查询统计", description = "检索链路分段耗时、慢查询统计与单库阈值覆盖（仅管理员）")
@RestController
@RequestMapping("/api/rag/slow-query")
@RequiredArgsConstructor
public class RagSlowQueryController {

    /** 审计模块 */
    private static final String AUDIT_MODULE = "RETRIEVAL";

    /** 审计动作：阈值变更 */
    private static final String AUDIT_ACTION_THRESHOLD = "RAG_SLOW_QUERY_THRESHOLD_UPDATE";

    private final RagSlowQueryStatService statService;

    private final OperationAuditService auditService;

    /**
     * 慢查询汇总 + TopN。
     *
     * @param query 过滤条件（时间范围、知识库、是否慢查询、缓存命中）
     * @return 统计结果
     */
    @Operation(summary = "慢查询统计", description = "按时间范围/知识库/是否慢查询/缓存命中筛选，返回汇总与 TopN 慢请求（内存采样，最多 1024 条）")
    @PreAuthorize("hasAuthority('monitor:view')")
    @GetMapping("/stat")
    public Result<RagSlowQueryStatResponse> stat(RagSlowQueryQuery query) {
        return Result.ok(statService.stat(query));
    }

    /**
     * 查询某知识库生效的慢查询阈值。
     *
     * @param kbId 知识库ID
     * @return 生效阈值与来源
     */
    @Operation(summary = "查询慢查询阈值", description = "返回该知识库生效阈值；未覆盖时回落到全局默认")
    @PreAuthorize("hasAuthority('monitor:view')")
    @GetMapping("/threshold/{kbId}")
    public Result<Map<String, Object>> threshold(@PathVariable("kbId") Long kbId) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("kbId", kbId);
        data.put("thresholdMs", statService.effectiveThreshold(kbId));
        data.put("override", statService.overrideThreshold(kbId).orElse(0L));
        return Result.ok(data);
    }

    /**
     * 设置单知识库阈值覆盖。
     *
     * @param kbId    知识库ID
     * @param request 请求体
     * @return 生效阈值
     */
    @Operation(summary = "设置慢查询阈值", description = "为单个知识库覆盖全局阈值（毫秒），立即生效，无需重启")
    @PreAuthorize("hasAuthority('monitor:view')")
    @PutMapping("/threshold/{kbId}")
    public Result<Map<String, Object>> updateThreshold(@PathVariable("kbId") Long kbId,
                                                       @RequestBody ThresholdUpdate request) {
        long thresholdMs = request == null ? 0L : request.thresholdMs();
        long effective = statService.saveThreshold(kbId, thresholdMs);
        writeAudit(kbId, "{\"thresholdMs\":" + effective + "}");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("kbId", kbId);
        data.put("thresholdMs", effective);
        return Result.ok("慢查询阈值已更新", data);
    }

    /**
     * 重置单知识库阈值覆盖（回到全局默认）。
     *
     * @param kbId 知识库ID
     * @return 结果
     */
    @Operation(summary = "重置慢查询阈值", description = "删除该库阈值覆盖，回到全局默认阈值")
    @PreAuthorize("hasAuthority('monitor:view')")
    @DeleteMapping("/threshold/{kbId}")
    public Result<Map<String, Object>> resetThreshold(@PathVariable("kbId") Long kbId) {
        statService.removeThreshold(kbId);
        writeAudit(kbId, "{\"reset\":true}");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("kbId", kbId);
        data.put("thresholdMs", statService.effectiveThreshold(kbId));
        return Result.ok("已重置为全局默认阈值", data);
    }

    /**
     * 写审计（失败不影响主流程）。
     *
     * @param kbId     知识库ID
     * @param snapshot 变更后快照（JSON 字符串）
     */
    private void writeAudit(Long kbId, String snapshot) {
        try {
            AuditRecordContext context = new AuditRecordContext();
            context.setModule(AUDIT_MODULE);
            context.setAction(AUDIT_ACTION_THRESHOLD);
            context.setKbId(kbId);
            context.setTargetName(String.valueOf(kbId));
            context.setAfterSnapshot(snapshot);
            context.setResult("SUCCESS");
            auditService.recordAsync(context);
        } catch (Exception ex) {
            log.warn("【P3-14】慢查询阈值审计写入失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 阈值更新请求体。
     *
     * @param thresholdMs 阈值（毫秒，必须为正）
     * @author 企业智能知识库项目组
     */
    public record ThresholdUpdate(long thresholdMs) {
    }
}
