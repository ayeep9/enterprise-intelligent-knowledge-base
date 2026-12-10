package com.enterprise.kb.rag.controller;

import com.enterprise.kb.audit.dto.AuditRecordContext;
import com.enterprise.kb.audit.service.OperationAuditService;
import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.rag.truncate.RagTruncateConfig;
import com.enterprise.kb.rag.truncate.RagTruncateConfigStore;
import com.enterprise.kb.rag.truncate.RagTruncateProperties;
import com.enterprise.kb.rag.truncate.RagTruncateStrategy;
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
 * 【P3-05】知识库上下文裁剪配置接口（读取 / 更新 / 重置）。
 *
 * <p><b>权限</b>：复用既有管理员权限 {@code monitor:view}（<b>不新增权限码</b>）；
 * 写操作写审计（模块 {@code RETRIEVAL}、动作 {@code RAG_CONTEXT_TRUNCATE_CONFIG_UPDATE}）。</p>
 *
 * <p><b>存储</b>：Redis {@code kb:rag:truncate:cfg:{kbId}}（<b>不新增表/无 DDL</b>）；
 * 配置变更会改变裁剪策略指纹 → P3-02 缓存 key 变化 → 旧缓存自动失效。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Tag(name = "13-RAG 上下文裁剪配置", description = "知识库级上下文窗口裁剪开关、token 上限与优先级策略（仅管理员）")
@RestController
@RequestMapping("/api/rag/truncate")
@RequiredArgsConstructor
public class RagTruncateController {

    private final RagTruncateProperties properties;

    private final RagTruncateConfigStore configStore;

    private final OperationAuditService auditService;

    /**
     * 读取知识库裁剪配置。
     *
     * @param kbId 知识库ID
     * @return 配置视图
     */
    @Operation(summary = "读取知识库裁剪配置", description = "未单独配置时 enabled 跟随全局，token 上限与策略取全局默认")
    @PreAuthorize("hasAuthority('monitor:view')")
    @GetMapping("/config")
    public Result<Map<String, Object>> config(@RequestParam("kbId") Long kbId) {
        RagTruncateConfig config = configStore.get(kbId).orElse(null);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("kbId", kbId);
        data.put("globalEnabled", properties.isEnabled());
        data.put("configured", config != null);
        data.put("enabled", config == null ? properties.isEnabled() : config.isEnabled());
        data.put("maxContextTokens", config == null || config.getMaxContextTokens() <= 0
                ? properties.getMaxContextTokens() : config.getMaxContextTokens());
        data.put("reserveAnswerTokens", properties.getReserveAnswerTokens());
        data.put("effectiveBudget", properties.effectiveBudget());
        data.put("strategy", config == null || config.getStrategy() == null || config.getStrategy().isBlank()
                ? RagTruncateStrategy.normalize(properties.getStrategy())
                : RagTruncateStrategy.normalize(config.getStrategy()));
        return Result.ok(data);
    }

    /**
     * 更新知识库裁剪配置。
     *
     * @param kbId 知识库ID
     * @param body 配置
     * @return 保存后的配置视图
     */
    @Operation(summary = "更新知识库裁剪配置", description = "更新后裁剪策略指纹变化，该库旧检索缓存自动失效")
    @PreAuthorize("hasAuthority('monitor:view')")
    @PutMapping("/config")
    public Result<Map<String, Object>> update(@RequestParam("kbId") Long kbId,
                                              @RequestBody TruncateConfigUpdate body) {
        RagTruncateConfig config = RagTruncateConfig.builder()
                .enabled(body != null && body.enabled())
                .maxContextTokens(body == null ? 0 : body.maxContextTokens())
                .strategy(RagTruncateStrategy.normalize(body == null ? null : body.strategy()))
                .build();
        configStore.save(kbId, config);
        writeAudit(kbId, config);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("kbId", kbId);
        data.put("enabled", config.isEnabled());
        data.put("maxContextTokens", config.getMaxContextTokens());
        data.put("strategy", config.getStrategy());
        return Result.ok("裁剪配置已更新（该库旧检索缓存已失效）", data);
    }

    /**
     * 重置为跟随全局。
     *
     * @param kbId 知识库ID
     * @return 结果
     */
    @Operation(summary = "重置知识库裁剪配置", description = "删除该库配置，回到跟随全局开关、token 上限与策略")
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
    private void writeAudit(Long kbId, RagTruncateConfig config) {
        try {
            AuditRecordContext context = new AuditRecordContext();
            context.setModule("RETRIEVAL");
            context.setAction("RAG_CONTEXT_TRUNCATE_CONFIG_UPDATE");
            context.setKbId(kbId);
            context.setTargetName(String.valueOf(kbId));
            context.setAfterSnapshot(config == null ? "{\"reset\":true}"
                    : "{\"enabled\":" + config.isEnabled() + ",\"maxContextTokens\":"
                    + config.getMaxContextTokens() + ",\"strategy\":\"" + config.getStrategy() + "\"}");
            context.setResult("SUCCESS");
            auditService.recordAsync(context);
        } catch (Exception ex) {
            log.warn("【P3-05】裁剪配置审计写入失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 配置更新请求体。
     *
     * @param enabled          是否启用
     * @param maxContextTokens 上下文 token 上限（0=全局默认）
     * @param strategy         优先级策略（score/recency）
     * @author 企业智能知识库项目组
     */
    public record TruncateConfigUpdate(boolean enabled, int maxContextTokens, String strategy) {
    }
}
