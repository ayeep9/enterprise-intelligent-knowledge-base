package com.enterprise.kb.rag.controller;

import com.enterprise.kb.audit.dto.AuditRecordContext;
import com.enterprise.kb.audit.service.OperationAuditService;
import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.rag.rewrite.RagRewriteConfig;
import com.enterprise.kb.rag.rewrite.RagRewriteConfigStore;
import com.enterprise.kb.rag.rewrite.RagRewriteProperties;
import com.enterprise.kb.rag.rewrite.RagRewriteStrategy;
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
 * 【P3-04】知识库查询改写配置接口（读取 / 更新 / 重置）。
 *
 * <p><b>权限</b>：复用既有管理员权限 {@code monitor:view}（<b>不新增权限码</b>）；
 * 写操作写审计（模块 {@code RETRIEVAL}、动作 {@code RAG_QUERY_REWRITE_CONFIG_UPDATE}）。</p>
 *
 * <p><b>存储</b>：Redis {@code kb:rag:rewrite:cfg:{kbId}}（<b>不新增表/无 DDL</b>）；
 * 配置变更会改变"改写策略指纹" → P3-02 缓存 key 变化 → 旧缓存自动失效。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Tag(name = "12-RAG 查询改写配置", description = "知识库级 query rewrite 开关与策略配置（仅管理员）")
@RestController
@RequestMapping("/api/rag/rewrite")
@RequiredArgsConstructor
public class RagRewriteController {

    private final RagRewriteProperties properties;

    private final RagRewriteConfigStore configStore;

    private final OperationAuditService auditService;

    /**
     * 读取知识库改写配置。
     *
     * @param kbId 知识库ID
     * @return 配置视图
     */
    @Operation(summary = "读取知识库改写配置", description = "未单独配置时 enabled 跟随全局开关，策略取全局默认")
    @PreAuthorize("hasAuthority('monitor:view')")
    @GetMapping("/config")
    public Result<Map<String, Object>> config(@RequestParam("kbId") Long kbId) {
        RagRewriteConfig config = configStore.get(kbId).orElse(null);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("kbId", kbId);
        data.put("globalEnabled", properties.isEnabled());
        data.put("configured", config != null);
        data.put("enabled", config == null ? properties.isEnabled() : config.isEnabled());
        data.put("strategy", config == null || config.getStrategy() == null || config.getStrategy().isBlank()
                ? RagRewriteStrategy.normalize(properties.getStrategy())
                : RagRewriteStrategy.normalize(config.getStrategy()));
        data.put("maxSubQueries", config == null || config.getMaxSubQueries() <= 0
                ? properties.getMaxSubQueries() : config.getMaxSubQueries());
        data.put("model", properties.getModel());
        return Result.ok(data);
    }

    /**
     * 更新知识库改写配置。
     *
     * @param kbId 知识库ID
     * @param body 配置
     * @return 保存后的配置视图
     */
    @Operation(summary = "更新知识库改写配置", description = "更新后改写策略指纹变化，该库旧检索缓存自动失效")
    @PreAuthorize("hasAuthority('monitor:view')")
    @PutMapping("/config")
    public Result<Map<String, Object>> update(@RequestParam("kbId") Long kbId,
                                              @RequestBody RewriteConfigUpdate body) {
        RagRewriteConfig config = RagRewriteConfig.builder()
                .enabled(body != null && body.enabled())
                .strategy(RagRewriteStrategy.normalize(body == null ? null : body.strategy()))
                .maxSubQueries(body == null ? 0 : body.maxSubQueries())
                .build();
        configStore.save(kbId, config);
        writeAudit(kbId, config);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("kbId", kbId);
        data.put("enabled", config.isEnabled());
        data.put("strategy", config.getStrategy());
        data.put("maxSubQueries", config.getMaxSubQueries());
        return Result.ok("改写配置已更新（该库旧检索缓存已失效）", data);
    }

    /**
     * 重置为跟随全局。
     *
     * @param kbId 知识库ID
     * @return 结果
     */
    @Operation(summary = "重置知识库改写配置", description = "删除该库配置，回到跟随全局开关与默认策略")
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
    private void writeAudit(Long kbId, RagRewriteConfig config) {
        try {
            AuditRecordContext context = new AuditRecordContext();
            context.setModule("RETRIEVAL");
            context.setAction("RAG_QUERY_REWRITE_CONFIG_UPDATE");
            context.setKbId(kbId);
            context.setTargetName(String.valueOf(kbId));
            context.setAfterSnapshot(config == null ? "{\"reset\":true}"
                    : "{\"enabled\":" + config.isEnabled() + ",\"strategy\":\"" + config.getStrategy()
                    + "\",\"maxSubQueries\":" + config.getMaxSubQueries() + "}");
            context.setResult("SUCCESS");
            auditService.recordAsync(context);
        } catch (Exception ex) {
            log.warn("【P3-04】改写配置审计写入失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 配置更新请求体。
     *
     * @param enabled       是否启用
     * @param strategy      策略（simple/multi/decompose）
     * @param maxSubQueries 子查询上限（0=全局默认）
     * @author 企业智能知识库项目组
     */
    public record RewriteConfigUpdate(boolean enabled, String strategy, int maxSubQueries) {
    }
}
