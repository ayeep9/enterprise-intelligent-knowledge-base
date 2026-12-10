package com.enterprise.kb.migration;

import com.enterprise.kb.common.api.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 【P5-05】迁移账本只读端点。
 *
 * <p><b>为什么放在 {@code /api/monitor} 下</b>：它是运维观测能力，不是业务能力；放在监控命名空间
 * 里，权限模型、文档分组、网关白名单都能直接复用。</p>
 *
 * <p><b>为什么没有写接口</b>：迁移记录一旦被写，就意味着"允许重放迁移"。{@code ALTER TABLE} /
 * {@code CREATE INDEX} / 权限 INSERT 都不保证幂等，误操作会把库改成半新半旧的状态。
 * 因此这里只暴露 {@code GET}，脏数据只允许运维连库手清（见 README 风险边界）。</p>
 *
 * <p><b>权限</b>：{@code monitor:migrate:view}（{@code db/41-migration-monitor-ops.sql}，仅 ROLE_ADMIN）。
 * 不复用 {@code monitor:view}：迁移账本包含失败项的错误栈，里面可能有库名、账号、SQL 片段。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag(name = "20-迁移账本", description = "版本化迁移的执行状态与错误栈（只读）")
@RestController
@RequestMapping("/api/monitor/migration")
@RequiredArgsConstructor
public class SchemaMigrationController {

    private final SchemaMigrationStatusService statusService;

    /**
     * 查询全部迁移记录。
     *
     * @return 汇总 + 明细
     */
    @Operation(summary = "迁移记录列表（只读）", description = "返回每个迁移版本的执行状态、耗时与错误栈；不含任何写操作")
    @PreAuthorize("hasAuthority('monitor:migrate:view')")
    @GetMapping("/list")
    public Result<Map<String, Object>> list() {
        List<Map<String, Object>> rows = statusService.list();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("summary", statusService.summary(rows));
        data.put("records", rows);
        return Result.ok(data);
    }
}
