package com.enterprise.kb.rag.controller;

import com.enterprise.kb.audit.annotation.AuditLog;
import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.rag.entity.VectorRebuildJobRecord;
import com.enterprise.kb.rag.vector.VectorCollectionRebuildService;
import com.enterprise.kb.rag.vector.VectorRebuildJobService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.Map;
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

/**
 * 【P5-02】向量集合受控重建运维接口。
 *
 * <p><b>为什么需要人工确认</b>：重建会先删集合再按新维度建，随后把全部切片标记为待向量化。
 * 删的瞬间到重向量化完成之间，向量路是空窗的（BM25 仍可用）。这种操作绝不能有
 * "自动触发"或"定时任务"的入口，必须由管理员看清维度对照后显式确认。</p>
 *
 * <p><b>三道闸</b>：开关 {@code app.rag.model.collection-rebuild.enabled}（默认 false）、
 * 入参 {@code confirm=true}、目标维度等于当前模型维度。任一不满足都返回业务错误，
 * <b>不产生任何写操作</b>。</p>
 *
 * <p><b>权限</b>：只授予 {@code rag:vector:rebuild}（仅 ROLE_ADMIN，见
 * {@code db/36-rag-vector-rebuild-ops.sql}）。与 P4-04 的死信运维一样，
 * "能看监控"与"能删数据"必须分开。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag(name = "18-RAG 向量运维", description = "向量集合维度对照与受控重建（仅管理员，默认关闭）")
@Slf4j
@Validated
@RestController
@RequestMapping("/api/rag/vector")
public class RagVectorOpsController {

    /** 重建服务（未装配时说明部署裁剪过，接口返回明确提示而不是 500）。 */
    @Autowired(required = false)
    private VectorCollectionRebuildService rebuildService;

    /** 【P5-03】重建任务账本（未装配时查询接口返回空结果，重建仍可用）。 */
    @Autowired(required = false)
    private VectorRebuildJobService jobService;

    /**
     * 只读：查看集合维度与模型维度是否一致（重建前必看）。
     *
     * @return 维度对照
     */
    @Operation(summary = "向量维度对照", description = "返回集合维度、模型维度、是否一致以及重建开关状态（只读）")
    @GetMapping("/dimension")
    @PreAuthorize("hasAuthority('rag:vector:rebuild')")
    public Result<Map<String, Object>> dimension() {
        if (rebuildService == null) {
            return Result.ok("重建服务未装配", Map.of());
        }
        return Result.ok(rebuildService.dimensionView());
    }

    /**
     * 受控重建集合：删旧集合 → 按目标维度建集合 → 标记切片待向量化 → 异步重向量化。
     *
     * @param targetDimension 目标维度（为空取当前模型维度）
     * @param confirm         必须为 true
     * @return 重建结果（jobId / 旧维度 / 新维度 / 待重向量化切片数）
     */
    @Operation(summary = "受控重建集合",
            description = "破坏性操作：默认关闭，需 confirm=true，且目标维度必须等于当前模型维度")
    @PostMapping("/rebuild-collection")
    @PreAuthorize("hasAuthority('rag:vector:rebuild')")
    @AuditLog(module = "VECTOR", action = "REBUILD_COLLECTION")
    public Result<Map<String, Object>> rebuild(@RequestParam(name = "targetDimension", required = false) Integer targetDimension,
                                               @RequestParam(name = "confirm", required = false) Boolean confirm) {
        if (rebuildService == null) {
            return Result.ok("重建服务未装配", Map.of());
        }
        return Result.ok(rebuildService.rebuild(targetDimension, confirm, currentUser()));
    }

    /**
     * 【P5-03】查询单个重建任务进度（只读，重启后续跑的任务也能查）。
     *
     * @param jobId 任务ID
     * @return 任务详情，不存在返回空 Map
     */
    @Operation(summary = "重建任务详情", description = "返回状态、进度、错误信息、耗时，以及按知识库拆分的子项进度")
    @GetMapping("/rebuild-job/{jobId}")
    @PreAuthorize("hasAuthority('monitor:view')")
    public Result<Map<String, Object>> rebuildJob(@PathVariable("jobId") String jobId) {
        if (jobService == null) {
            return Result.ok("任务账本未装配", Map.of());
        }
        VectorRebuildJobRecord record = jobService.get(jobId);
        if (record == null) {
            return Result.ok("任务不存在或已被清理", Map.of("jobId", jobId, "found", false));
        }
        // 【P5-04】详情带子项：多库时"进度没走完"要能追到具体是哪个库。
        Map<String, Object> data = jobService.viewWithItems(record);
        data.put("found", true);
        return Result.ok(data);
    }

    /**
     * 【P5-03】分页查询重建任务（按创建时间倒序）。
     *
     * @param current 页码
     * @param size    每页条数
     * @param status  状态过滤（可空）
     * @param failedOnly 【P5-04】true=只返回存在失败子项的任务
     * @return 分页结果
     */
    @Operation(summary = "重建任务列表",
            description = "分页倒序；status 可过滤 INIT/RUNNING/SUCCESS/FAILED/ROLLBACK；failedOnly=true 只列有失败库的任务")
    @GetMapping("/rebuild-job/list")
    @PreAuthorize("hasAuthority('monitor:view')")
    public Result<PageResult<Map<String, Object>>> rebuildJobList(
            @RequestParam(name = "current", required = false, defaultValue = "1") long current,
            @RequestParam(name = "size", required = false, defaultValue = "10") long size,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "failedOnly", required = false, defaultValue = "false") boolean failedOnly) {
        if (jobService == null) {
            return Result.ok(new PageResult<>(java.util.List.of(), 0L, current, size));
        }
        return Result.ok(jobService.list(current, size, status, failedOnly));
    }

    /**
     * 【P5-04】失败子项一键重触发：只重试 FAILED 的知识库，成功的库跳过。
     *
     * <p>为什么不重建集合：集合维度在上一轮已经建好，失败的只是"切片没算完"；
     * 再删一次集合会让已经成功的库也进入空窗期。</p>
     *
     * @param jobId   任务ID
     * @param confirm 必须为 true
     * @return 重试的知识库列表与被跳过的库
     */
    @Operation(summary = "失败子项重触发",
            description = "只重试 FAILED 子项，跳过多 SUCCESS 子项；需 confirm=true 且重建开关开启；不重建集合")
    @PostMapping("/rebuild-job/{jobId}/retrigger")
    @PreAuthorize("hasAuthority('rag:vector:rebuild')")
    @AuditLog(module = "VECTOR", action = "RETRIGGER_REBUILD_JOB")
    public Result<Map<String, Object>> retrigger(@PathVariable("jobId") String jobId,
                                                 @RequestParam(name = "confirm", required = false) Boolean confirm) {
        if (jobService == null) {
            return Result.ok("任务账本未装配", Map.of());
        }
        return Result.ok(jobService.retrigger(jobId, Boolean.TRUE.equals(confirm), currentUser()));
    }

    /** 当前操作人（未登录/无上下文时回 unknown，绝不因为取不到人而失败）。 */
    private String currentUser() {
        try {
            com.enterprise.kb.common.security.LoginUser user =
                    com.enterprise.kb.common.security.SecurityUtils.getLoginUserOrNull();
            return user == null || user.getUsername() == null ? "unknown" : user.getUsername();
        } catch (RuntimeException ex) {
            return "unknown";
        }
    }
}
