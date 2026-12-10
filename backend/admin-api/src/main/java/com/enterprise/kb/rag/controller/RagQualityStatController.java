package com.enterprise.kb.rag.controller;

import com.enterprise.kb.audit.annotation.AuditLog;
import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.rag.dto.RagQualityFailStatVO;
import com.enterprise.kb.rag.dto.RagQualityKbStatVO;
import com.enterprise.kb.rag.dto.RagQualityOverviewVO;
import com.enterprise.kb.rag.dto.RagQualityStatQuery;
import com.enterprise.kb.rag.dto.RagQualityTrendVO;
import com.enterprise.kb.rag.service.RagQualityStatService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 【P3-10】RAG 检索质量统计看板接口（<b>全部只读</b>）。
 *
 * <p><b>权限</b>：四个接口都要求 {@code rag:quality:view}（授予 ROLE_ADMIN 与 ROLE_KB_MANAGER；
 * 普通查看者无此权限）。</p>
 *
 * <p><b>数据权限</b>：管理员统计全量；知识库管理员只能统计自己的可读知识库范围
 * （在 Service 层下推为 SQL 条件），<b>范围由后端判定，前端传什么都没用</b>。</p>
 *
 * <p><b>查询保护</b>：时间范围未传时默认最近 7 天；单次最多 90 天，超出返回 10001。</p>
 *
 * <p><b>审计</b>：按需求四个只读接口都埋 {@code @AuditLog}（模块 {@code RETRIEVAL}），
 * 便于追溯"谁在什么时候看了什么范围的质量数据"。</p>
 *
 * <p><b>只读保证</b>：本控制器与 {@link RagQualityStatService} 只调用聚合查询，
 * <b>不触碰</b>检索历史、用户反馈的任何写入/更新/删除路径。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag(name = "18-RAG 检索质量看板", description = "基于检索历史与用户反馈的只读质量统计")
@Slf4j
@Validated
@RestController
@RequestMapping("/api/rag/quality")
@RequiredArgsConstructor
public class RagQualityStatController {

    private final RagQualityStatService qualityStatService;

    /**
     * 总览大盘指标。
     *
     * @param query 时间范围（可空=最近 7 天）
     * @return 总览
     */
    @Operation(summary = "质量总览", description = "总检索量、有效检索量、反馈量与点赞率、异常占比")
    @AuditLog(module = "RETRIEVAL", action = "RAG_QUALITY_OVERVIEW", targetIdIndex = -1)
    @PreAuthorize("hasAuthority('rag:quality:view')")
    @GetMapping("/overview")
    public Result<RagQualityOverviewVO> overview(RagQualityStatQuery query) {
        return Result.ok(qualityStatService.overview(query));
    }

    /**
     * 按日趋势。
     *
     * @param query 时间范围
     * @return 每日数据点（升序）
     */
    @Operation(summary = "质量趋势", description = "按日返回检索次数、有效检索、点赞、点踩，供折线图使用")
    @AuditLog(module = "RETRIEVAL", action = "RAG_QUALITY_TREND", targetIdIndex = -1)
    @PreAuthorize("hasAuthority('rag:quality:view')")
    @GetMapping("/trend")
    public Result<List<RagQualityTrendVO>> trend(RagQualityStatQuery query) {
        return Result.ok(qualityStatService.trend(query));
    }

    /**
     * 按知识库维度统计。
     *
     * @param query 时间范围
     * @return 各知识库统计（检索量倒序）
     */
    @Operation(summary = "知识库维度统计", description = "各知识库检索量、点赞、点踩与点赞率；多库检索按命中的每个库各计一次")
    @AuditLog(module = "RETRIEVAL", action = "RAG_QUALITY_KB_STAT", targetIdIndex = -1)
    @PreAuthorize("hasAuthority('rag:quality:view')")
    @GetMapping("/kb-stat")
    public Result<List<RagQualityKbStatVO>> kbStat(RagQualityStatQuery query) {
        return Result.ok(qualityStatService.kbStat(query));
    }

    /**
     * 检索失败分布统计。
     *
     * @param query 时间范围
     * @return 状态分布与占比
     */
    @Operation(summary = "失败分布统计", description = "success / partial_fail / fail 的数量与占比")
    @AuditLog(module = "RETRIEVAL", action = "RAG_QUALITY_FAIL_STAT", targetIdIndex = -1)
    @PreAuthorize("hasAuthority('rag:quality:view')")
    @GetMapping("/fail-stat")
    public Result<RagQualityFailStatVO> failStat(RagQualityStatQuery query) {
        return Result.ok(qualityStatService.failStat(query));
    }
}
