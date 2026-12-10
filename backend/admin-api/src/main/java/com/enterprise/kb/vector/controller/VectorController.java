package com.enterprise.kb.vector.controller;

import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.vector.dto.SearchRequest;
import com.enterprise.kb.vector.dto.SearchResponse;
import com.enterprise.kb.vector.dto.VectorStatsResponse;
import com.enterprise.kb.vector.dto.VectorizeResponse;
import com.enterprise.kb.vector.service.RetrievalService;
import com.enterprise.kb.vector.service.VectorizationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 向量化与检索接口。
 *
 * <p>统一挂在 {@code /api/vector} 下：向量化与检索是同一套能力的两端，
 * 放在一起比散落到文档接口中更好找。</p>
 *
 * @author 企业智能知识库项目组
 */
@Validated
@Tag(name = "07-向量化与检索", description = "切片向量化（异步）、相似度检索、向量化状态")
@RestController
@RequestMapping("/api/vector")
@RequiredArgsConstructor
public class VectorController {

    private final VectorizationService vectorizationService;
    private final RetrievalService retrievalService;

    /**
     * 触发某个文档的向量化（异步）。
     *
     * @param documentId 文档ID
     * @return 触发结果
     */
    @Operation(summary = "触发文档向量化",
            description = "异步执行：把该文档下「待向量化」与「向量化失败」的切片写入向量库")
    @PreAuthorize("hasAuthority('doc:parse')")
    @PostMapping("/documents/{documentId}/vectorize")
    public Result<VectorizeResponse> vectorizeDocument(@PathVariable("documentId") Long documentId) {
        return Result.ok("已提交向量化任务", vectorizationService.triggerDocumentVectorization(documentId));
    }

    /**
     * 触发某个知识库的批量向量化（异步）。
     *
     * @param kbId  知识库ID
     * @param limit 单次处理上限
     * @return 触发结果
     */
    @Operation(summary = "触发知识库批量向量化",
            description = "用于补齐历史数据或重试失败切片；单次最多处理 limit 个切片")
    @PreAuthorize("hasAuthority('doc:parse')")
    @PostMapping("/knowledge-bases/{kbId}/vectorize")
    public Result<VectorizeResponse> vectorizeKnowledgeBase(
            @PathVariable("kbId") Long kbId,
            @RequestParam(value = "limit", required = false)
            @Min(value = 1, message = "limit 最小为 1")
            @Max(value = 5000, message = "limit 最大为 5000") Integer limit) {
        return Result.ok("已提交向量化任务", vectorizationService.triggerKnowledgeBaseVectorization(kbId, limit));
    }

    /**
     * 相似度检索。
     *
     * @param request 检索请求
     * @return 检索结果
     */
    @Operation(summary = "向量检索",
            description = "在【当前用户可见的知识库】范围内做相似度检索；传入的 kbIds 只会收窄范围，不会越权")
    @PreAuthorize("hasAuthority('kb:search')")
    @PostMapping("/search")
    public Result<SearchResponse> search(@Valid @RequestBody SearchRequest request) {
        return Result.ok(retrievalService.search(request));
    }

    /**
     * 向量化状态总览。
     *
     * @return 状态
     */
    @Operation(summary = "向量化状态总览",
            description = "返回 Embedding 实现、维度、向量库实体数，以及待处理/已向量化/失败切片数")
    @PreAuthorize("hasAuthority('kb:list')")
    @GetMapping("/stats")
    public Result<VectorStatsResponse> stats() {
        return Result.ok(vectorizationService.stats());
    }
}
