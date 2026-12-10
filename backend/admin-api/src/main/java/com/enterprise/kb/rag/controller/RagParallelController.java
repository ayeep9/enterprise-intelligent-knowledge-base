package com.enterprise.kb.rag.controller;

import com.enterprise.kb.audit.dto.AuditRecordContext;
import com.enterprise.kb.audit.service.OperationAuditService;
import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.rag.parallel.RagParallelConfig;
import com.enterprise.kb.rag.parallel.RagParallelConfigStore;
import com.enterprise.kb.rag.parallel.RagParallelProperties;
import com.enterprise.kb.rag.service.ParallelKbRetrievalService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 【P3-07】知识库并行检索配置接口（读取 / 更新 / 重置）。
 *
 * <p><b>权限</b>：复用既有管理员权限 {@code monitor:view}（<b>不新增权限码</b>）；
 * 写操作写审计（模块 {@code RETRIEVAL}、动作 {@code RAG_PARALLEL_KB_CONFIG_UPDATE}）。</p>
 *
 * <p><b>存储</b>：Redis {@code kb:rag:parallel:cfg:{kbId}}（<b>不新增表/无 DDL</b>）；
 * 配置变更会改变并行检索策略指纹 → 缓存 key 变化 → 旧缓存自动失效。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Tag(name = "15-RAG 并行检索配置", description = "知识库级并行检索开关与优先级（仅管理员）")
@RestController
@RequestMapping("/api/rag/parallel")
@RequiredArgsConstructor
public class RagParallelController {

    private final RagParallelProperties properties;

    private final RagParallelConfigStore configStore;

    private final ParallelKbRetrievalService parallelService;

    private final OperationAuditService auditService;

    /**
     * 读取知识库并行配置。
     *
     * @param kbId 知识库ID
     * @return 配置视图
     */
    @Operation(summary = "读取知识库并行配置", description = "未单独配置时 enabled 跟随全局；同时返回当前合并策略")
    @PreAuthorize("hasAuthority('monitor:view')")
    @GetMapping("/config")
    public Result<Map<String, Object>> config(@RequestParam("kbId") Long kbId) {
        RagParallelConfig config = configStore.get(kbId).orElse(null);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("kbId", kbId);
        data.put("globalEnabled", properties.isEnabled());
        data.put("configured", config != null);
        data.put("enabled", config == null ? properties.isEnabled() : config.isEnabled());
        data.put("priority", config == null ? 0 : config.getPriority());
        data.put("mergeStrategy", parallelService.resolveStrategy());
        data.put("taskTimeoutMs", properties.getTaskTimeoutMs());
        return Result.ok(data);
    }

    /**
     * 更新知识库并行配置。
     *
     * @param kbId 知识库ID
     * @param body 配置
     * @return 保存后的配置视图
     */
    @Operation(summary = "更新知识库并行配置", description = "更新后并行策略指纹变化，该库旧检索缓存自动失效")
    @PreAuthorize("hasAuthority('monitor:view')")
    @PutMapping("/config")
    public Result<Map<String, Object>> update(@RequestParam("kbId") Long kbId,
                                              @RequestBody ParallelConfigUpdate body) {
        RagParallelConfig config = RagParallelConfig.builder()
                .enabled(body != null && body.enabled())
                .priority(body == null ? 0 : body.priority())
                .build();
        configStore.save(kbId, config);
        writeAudit(kbId, config);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("kbId", kbId);
        data.put("enabled", config.isEnabled());
        data.put("priority", config.getPriority());
        data.put("mergeStrategy", parallelService.resolveStrategy());
        return Result.ok("并行配置已更新（该库旧检索缓存已失效）", data);
    }

    /**
     * 重置为跟随全局。
     *
     * @param kbId 知识库ID
     * @return 结果
     */
    @Operation(summary = "重置知识库并行配置", description = "删除该库配置，回到跟随全局并行检索参数")
    @PreAuthorize("hasAuthority('monitor:view')")
    @DeleteMapping("/config")
    public Result<Map<String, Object>> reset(@RequestParam("kbId") Long kbId) {
        configStore.remove(kbId);
        writeAudit(kbId, null);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("kbId", kbId);
        data.put("configured", false);
        return Result.ok("已重置为跟随全局配置", data);
    }

    /**
     * 写审计（失败不影响主流程）。
     *
     * @param kbId   知识库ID
     * @param config 新配置（null=重置）
     */
    private void writeAudit(Long kbId, RagParallelConfig config) {
        try {
            AuditRecordContext context = new AuditRecordContext();
            context.setModule("RETRIEVAL");
            context.setAction("RAG_PARALLEL_KB_CONFIG_UPDATE");
            context.setKbId(kbId);
            context.setTargetName(String.valueOf(kbId));
            context.setAfterSnapshot(config == null ? "{\"reset\":true}"
                    : "{\"enabled\":" + config.isEnabled() + ",\"priority\":" + config.getPriority() + "}");
            context.setResult("SUCCESS");
            auditService.recordAsync(context);
        } catch (Exception ex) {
            log.warn("【P3-07】并行配置审计写入失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 配置更新请求体。
     *
     * @param enabled  是否参与并行
     * @param priority 知识库优先级序号（separate 策略使用）
     * @author 企业智能知识库项目组
     */
    public record ParallelConfigUpdate(boolean enabled, int priority) {
    }
}
