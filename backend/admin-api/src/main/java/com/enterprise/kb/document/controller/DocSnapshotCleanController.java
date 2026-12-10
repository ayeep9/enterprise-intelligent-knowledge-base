package com.enterprise.kb.document.controller;

import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.document.dto.DocSnapshotCleanConfigResponse;
import com.enterprise.kb.document.dto.DocSnapshotCleanTask;
import com.enterprise.kb.document.service.DocSnapshotCleanService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 【P2-22】文档快照清理接口（管理员手动清理 + 进度查询 + 配置查询）。
 *
 * <p>路径前缀 {@code /api/doc/snapshot/clean}（与 P2-21 的快照读写接口分开：
 * 这是<b>全局运维动作</b>，权限码独立为 {@code doc:snapshot:clean}，只授予 ROLE_ADMIN）。</p>
 *
 * <p><b>审计口径</b>：清理动作本身不走 {@code @AuditLog} 切面——它既可能由定时任务触发（无 HTTP 请求），
 * 也是异步完成的（切面在请求返回时就写完了，拿不到清理条数）。因此清理服务在任务结束时
 * 自己写一条审计（module=DOCUMENT、action=SNAPSHOT_CLEAN，含触发方式与清理条数）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag(name = "文档快照清理", description = "文档历史版本快照的过期清理与数量上限管控")
@Validated
@RestController
@RequestMapping("/api/doc/snapshot/clean")
@RequiredArgsConstructor
public class DocSnapshotCleanController {

    private final DocSnapshotCleanService cleanService;

    /**
     * 查询清理配置（保留天数 / 单文档最大版本 / cron / 是否运行中）。
     *
     * @return 配置
     */
    @Operation(summary = "快照清理配置", description = "返回保留天数、单文档最大版本数、定时 cron、批大小与当前运行状态")
    @PreAuthorize("hasAuthority('doc:snapshot:clean')")
    @GetMapping("/config")
    public Result<DocSnapshotCleanConfigResponse> config() {
        return Result.ok(cleanService.config());
    }

    /**
     * 手动触发清理（异步，立即返回 taskId）。
     *
     * @return 任务（status=REJECTED 表示未启动，message 说明原因）
     */
    @Operation(summary = "手动执行快照清理",
            description = "异步执行，立即返回 taskId；已有任务运行或锁被占用时返回 status=REJECTED 与原因")
    @PreAuthorize("hasAuthority('doc:snapshot:clean')")
    @PostMapping("/manual")
    public Result<DocSnapshotCleanTask> manual() {
        DocSnapshotCleanTask task = cleanService.manualClean();
        return Result.ok(task.getMessage(), task);
    }

    /**
     * 查询清理任务进度（待清理 / 已清理）。
     *
     * @param taskId 任务ID
     * @return 任务进度
     */
    @Operation(summary = "查询清理进度", description = "按 taskId 查询；任务进度保留 7 天")
    @PreAuthorize("hasAuthority('doc:snapshot:clean')")
    @GetMapping("/status/{taskId}")
    public Result<DocSnapshotCleanTask> status(@PathVariable("taskId") String taskId) {
        return Result.ok(cleanService.getTask(taskId));
    }
}
