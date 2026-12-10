package com.enterprise.kb.rag.controller;

import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.rag.dto.QueryAnalyzeRequest;
import com.enterprise.kb.rag.dto.QueryAnalysisResponse;
import com.enterprise.kb.rag.dto.RagQueryRequest;
import com.enterprise.kb.rag.dto.RagQueryResponse;
import com.enterprise.kb.rag.service.RagQueryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 查询路由与 RAG 检索接口。
 *
 * <p>两个接口的分工：{@code /query} 是对外主入口（路由 + 召回）；
 * {@code /analyze} 只做路由判定，用于调试与演示——路由是隐式决策，
 * 有个能单独查看判定结果的入口，调参和排查才不至于靠猜。</p>
 *
 * @author 企业智能知识库项目组
 */
@Validated
@Tag(name = "08-查询路由与RAG", description = "意图路由、混合检索、路由判定调试")
@RestController
@RequestMapping("/api/rag")
@RequiredArgsConstructor
public class RagController {

    private final RagQueryService ragQueryService;

    /**
     * RAG 查询：自动路由到简单检索或复合任务处理。
     *
     * @param request 查询请求
     * @return 查询响应（含上下文与路由信息）
     */
    @Operation(summary = "RAG 查询",
            description = "自动判定意图：简单问题走混合检索；复合任务走多子查询检索并融合结果")
    @PreAuthorize("hasAuthority('kb:search')")
    @PostMapping("/query")
    public Result<RagQueryResponse> query(@Valid @RequestBody RagQueryRequest request) {
        return Result.ok(ragQueryService.query(request));
    }

    /**
     * 只做路由判定。
     *
     * @param request 判定请求
     * @return 路由判定详情
     */
    @Operation(summary = "路由判定（调试）",
            description = "只返回意图分类、置信度、判定理由与拆出的子查询，不执行检索")
    @PreAuthorize("hasAuthority('kb:search')")
    @PostMapping("/analyze")
    public Result<QueryAnalysisResponse> analyze(@Valid @RequestBody QueryAnalyzeRequest request) {
        return Result.ok(ragQueryService.analyze(request.getQuery().strip()));
    }
}
