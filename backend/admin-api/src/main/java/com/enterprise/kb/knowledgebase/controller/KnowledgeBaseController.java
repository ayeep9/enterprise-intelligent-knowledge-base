package com.enterprise.kb.knowledgebase.controller;

import com.enterprise.kb.audit.annotation.AuditLog;

import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.knowledgebase.dto.KbMemberRequest;
import com.enterprise.kb.knowledgebase.dto.KbMemberResponse;
import com.enterprise.kb.knowledgebase.dto.KnowledgeBaseRequest;
import com.enterprise.kb.knowledgebase.dto.KnowledgeBaseResponse;
import com.enterprise.kb.knowledgebase.service.KnowledgeBaseService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 知识库与成员管理接口（阶段10 补齐,关闭遗留项 F-1）。
 *
 * <p><b>权限点全部复用阶段2 已初始化的既有权限</b>（kb:list / kb:create / kb:update /
 * kb:delete / kb:member:manage），因此<b>不需要改动权限表与初始化数据</b>，
 * 也不需要重新执行 db 脚本。</p>
 *
 * <p>接口契约（路径、方法、权限点）在阶段9 做前端时已先行确定并写入
 * {@code frontend/README.md} 与 {@code frontend/src/api/knowledgebase.ts}，
 * 本实现与之逐条对齐——因此前端只需把 {@code VITE_MOCK_ENABLED} 置为 false 即可切换，
 * 代码一行都不用改。</p>
 *
 * @author 企业智能知识库项目组
 */
@Validated
@Tag(name = "11-知识库管理", description = "知识库 CRUD 与成员权限管理")
@RestController
@RequestMapping("/api/knowledge-bases")
@RequiredArgsConstructor
    @AuditLog(module = "KB", snapshotType = "KB")
public class KnowledgeBaseController {

    private final KnowledgeBaseService knowledgeBaseService;

    /**
     * 查询我可见的知识库。
     *
     * @return 知识库列表
     */
    @Operation(summary = "查询我可见的知识库",
            description = "公开的 + 自己拥有的 + 被直接或通过角色授权的，按更新时间倒序")
    @PreAuthorize("hasAuthority('kb:list')")
    @GetMapping
    public Result<List<KnowledgeBaseResponse>> list() {
        return Result.ok(knowledgeBaseService.listMine());
    }

    /**
     * 创建知识库。
     *
     * @param request 创建请求
     * @return 新建的知识库
     */
    @Operation(summary = "创建知识库", description = "当前登录用户即所有者；可见性默认私有")
    @PreAuthorize("hasAuthority('kb:create')")
    @PostMapping
    public Result<KnowledgeBaseResponse> create(@Valid @RequestBody KnowledgeBaseRequest request) {
        return Result.ok("知识库已创建", knowledgeBaseService.create(request));
    }

    /**
     * 修改知识库。
     *
     * @param kbId    知识库ID
     * @param request 修改请求
     * @return 更新后的知识库
     */
    @Operation(summary = "修改知识库", description = "仅所有者或 WRITE/ADMIN 成员；只更新请求中出现的字段")
    @PreAuthorize("hasAuthority('kb:update')")
    @PatchMapping("/{kbId}")
    public Result<KnowledgeBaseResponse> update(@PathVariable("kbId") Long kbId,
                                                @Valid @RequestBody KnowledgeBaseRequest request) {
        return Result.ok("知识库已更新", knowledgeBaseService.update(kbId, request));
    }

    /**
     * 删除知识库。
     *
     * @param kbId 知识库ID
     * @return 空响应
     */
    @Operation(summary = "⚠️ 高危操作：删除知识库",
            description = "仅所有者；级联删除其下文档（含对象存储、切片与向量）与成员授权，不可恢复")
    @PreAuthorize("hasAuthority('kb:delete')")
    @DeleteMapping("/{kbId}")
    public Result<Void> delete(@PathVariable("kbId") Long kbId) {
        knowledgeBaseService.delete(kbId);
        return Result.ok();
    }

    /**
     * 查询成员列表。
     *
     * @param kbId 知识库ID
     * @return 成员列表
     */
    @Operation(summary = "查询成员列表", description = "仅所有者或 ADMIN 成员；所有者拥有隐式 ADMIN 权限")
    @PreAuthorize("hasAuthority('kb:member:manage')")
    @GetMapping("/{kbId}/members")
    public Result<List<KbMemberResponse>> listMembers(@PathVariable("kbId") Long kbId) {
        return Result.ok(knowledgeBaseService.listMembers(kbId));
    }

    /**
     * 新增成员。
     *
     * @param kbId    知识库ID
     * @param request 成员请求
     * @return 新增的成员
     */
    @Operation(summary = "新增成员", description = "主体可以是用户或角色；给角色授权后该角色下所有用户自动获得权限")
    @PreAuthorize("hasAuthority('kb:member:manage')")
    @PostMapping("/{kbId}/members")
    public Result<KbMemberResponse> addMember(@PathVariable("kbId") Long kbId,
                                              @Valid @RequestBody KbMemberRequest request) {
        return Result.ok("成员已添加", knowledgeBaseService.addMember(kbId, request));
    }

    /**
     * 调整成员权限级别。
     *
     * @param kbId     知识库ID
     * @param memberId 成员记录ID
     * @param request  成员请求（只取 perm）
     * @return 更新后的成员
     */
    @Operation(summary = "调整成员权限级别")
    @PreAuthorize("hasAuthority('kb:member:manage')")
    @PatchMapping("/{kbId}/members/{memberId}")
    public Result<KbMemberResponse> updateMember(@PathVariable("kbId") Long kbId,
                                                 @PathVariable("memberId") Long memberId,
                                                 @Valid @RequestBody KbMemberRequest request) {
        return Result.ok("权限已调整", knowledgeBaseService.updateMember(kbId, memberId, request.getPerm()));
    }

    /**
     * 移除成员。
     *
     * @param kbId     知识库ID
     * @param memberId 成员记录ID
     * @return 空响应
     */
    @Operation(summary = "⚠️ 高危操作：移除成员")
    @PreAuthorize("hasAuthority('kb:member:manage')")
    @DeleteMapping("/{kbId}/members/{memberId}")
    public Result<Void> removeMember(@PathVariable("kbId") Long kbId,
                                     @PathVariable("memberId") Long memberId) {
        knowledgeBaseService.removeMember(kbId, memberId);
        return Result.ok();
    }
}
