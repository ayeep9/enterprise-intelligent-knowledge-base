package com.enterprise.kb.rag.controller;

import com.enterprise.kb.audit.annotation.AuditLog;
import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.rag.dto.RagCaseLabelVO;
import com.enterprise.kb.rag.dto.RagFailureCaseQuery;
import com.enterprise.kb.rag.dto.RagFailureCaseVO;
import com.enterprise.kb.rag.service.RagFailureCaseService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 【P3-11】失败案例挖掘接口（<b>全部只读</b>）：分页预览 + CSV 导出。
 *
 * <p><b>权限</b>：复用质量看板的 {@code rag:quality:view}（ROLE_ADMIN + ROLE_KB_MANAGER），
 * 与 P3-10 保持完全一致；普通查看者无此权限。</p>
 *
 * <p><b>数据权限</b>：管理员看全量；知识库管理员只能看自己可读知识库范围内的案例，
 * 且响应中的知识库 ID/名称同样按权限裁剪（不泄露无权知识库）。</p>
 *
 * <p><b>查询保护</b>：时间范围不传默认最近 7 天、含首尾最多 90 天；导出单次上限 1000 条，
 * 超出会明确报错要求缩小范围。</p>
 *
 * <p><b>脱敏</b>：导出只含 query、知识库名称/ID、检索状态、反馈类型、用户评语、检索时间、
 * chunk 摘要；不含文档原文与用户隐私字段。</p>
 *
 * <p><b>【P3-12】</b>：分页与导出都支持 {@code labels} 多选（语义为<b>任一命中</b>），
 * 并新增 {@code GET /label/list} 下发标签字典；标签本身是只读派生数据，
 * 接口集合里没有任何写标签的入口。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag(name = "19-RAG 失败案例挖掘", description = "检索失败/点踩案例的筛选预览与 CSV 导出（只读）")
@Slf4j
@Validated
@RestController
@RequestMapping("/api/rag/failure-case")
@RequiredArgsConstructor
public class RagFailureCaseController {

    private final RagFailureCaseService failureCaseService;

    /**
     * 分页预览失败案例。
     *
     * @param query 查询条件
     * @return 分页结果
     */
    @Operation(summary = "失败案例分页预览",
            description = "筛选检索失败（fail/partial_fail）或用户点踩的案例；支持时间段、知识库多选、状态、"
                    + "反馈类型、关键词与标签多选（标签语义为任一命中）")
    @AuditLog(module = "RETRIEVAL", action = "RAG_FAILURE_CASE_PAGE", targetIdIndex = -1)
    @PreAuthorize("hasAuthority('rag:quality:view')")
    @GetMapping("/page")
    public Result<PageResult<RagFailureCaseVO>> page(RagFailureCaseQuery query) {
        return Result.ok(failureCaseService.page(query));
    }

    /**
     * 【P3-12】标签字典（前端标签多选框与标签列渲染用）。
     *
     * <p>不需要时间范围，只校验权限；字典由后端枚举下发，前端不硬编码标签常量。</p>
     *
     * @return 标签字典（按枚举声明顺序）
     */
    @Operation(summary = "失败案例标签字典",
            description = "返回全部自动标签的编码/中文名/规则说明，以及是否由反馈实时派生（user_dislike）")
    @PreAuthorize("hasAuthority('rag:quality:view')")
    @GetMapping("/label/list")
    public Result<List<RagCaseLabelVO>> labelList() {
        return Result.ok(failureCaseService.labelDictionary());
    }

    /**
     * 导出失败案例（CSV，UTF-8 BOM，Excel 可直接打开）。
     *
     * @param query 查询条件
     * @return CSV 文件响应
     */
    @Operation(summary = "失败案例 CSV 导出",
            description = "与预览同一套筛选条件；UTF-8 BOM，单次上限 1000 条，超出请缩小范围；字段已脱敏")
    @AuditLog(module = "RETRIEVAL", action = "RAG_FAILURE_CASE_EXPORT", targetIdIndex = -1)
    @PreAuthorize("hasAuthority('rag:quality:view')")
    @GetMapping("/export")
    public ResponseEntity<byte[]> export(RagFailureCaseQuery query) {
        String csv = failureCaseService.exportCsv(query);
        String fileName = "rag-failure-cases-"
                + LocalDateTime.now().toString().replace(":", "").substring(0, 15) + ".csv";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + fileName + "\"")
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(csv.getBytes(StandardCharsets.UTF_8));
    }
}
