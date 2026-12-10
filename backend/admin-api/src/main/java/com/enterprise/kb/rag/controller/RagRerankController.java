package com.enterprise.kb.rag.controller;

import com.enterprise.kb.audit.dto.AuditRecordContext;
import com.enterprise.kb.audit.service.OperationAuditService;
import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.rag.rerank.RagRerankConfig;
import com.enterprise.kb.rag.rerank.RagRerankConfigStore;
import com.enterprise.kb.rag.rerank.RagRerankProperties;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 【P3-03】知识库重排配置接口（读取 / 更新）。
 *
 * <p><b>权限</b>：复用既有管理员权限 {@code monitor:view}（与 P3-02 缓存治理接口一致，
 * <b>不新增权限码</b>）；更新动作写审计（模块 {@code RETRIEVAL}、动作 {@code RAG_RERANK_CONFIG_UPDATE}）。</p>
 *
 * <p><b>存储</b>：配置落 Redis（{@code kb:rag:rerank:cfg:{kbId}}），<b>不新增数据库表/DDL</b>；
 * 配置变更会改变重排配置指纹 → P3-02 缓存 key 变化 → 旧缓存自动失效。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Tag(name = "11-RAG 重排配置", description = "知识库级 rerank 开关与 topN 配置（仅管理员）")
@RestController
@RequestMapping("/api/rag/rerank")
@RequiredArgsConstructor
public class RagRerankController {

    private final RagRerankProperties properties;

    private final RagRerankConfigStore configStore;

    private final OperationAuditService auditService;

    /**
     * 读取某知识库的重排配置（未单独配置时返回"跟随全局"）。
     *
     * @param kbId 知识库ID
     * @return 配置视图
     */
    @Operation(summary = "读取知识库重排配置", description = "未单独配置时 enabled 跟随全局开关，topN 取全局默认")
    @PreAuthorize("hasAuthority('monitor:view')")
    @GetMapping("/config")
    public Result<Map<String, Object>> config(@RequestParam("kbId") Long kbId) {
        RagRerankConfig config = configStore.get(kbId).orElse(null);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("kbId", kbId);
        data.put("globalEnabled", properties.isEnabled());
        data.put("configured", config != null);
        data.put("enabled", config == null ? properties.isEnabled() : config.isEnabled());
        data.put("topN", config == null || config.getTopN() <= 0 ? properties.getTopN() : config.getTopN());
        data.put("candidateTopN", properties.getCandidateTopN());
        data.put("model", properties.getModel());
        return Result.ok(data);
    }

    /**
     * 更新某知识库的重排配置。
     *
     * @param kbId  知识库ID
     * @param body  配置（enabled / topN）
     * @return 保存后的配置视图
     */
    @Operation(summary = "更新知识库重排配置", description = "更新后重排配置指纹变化，该库旧检索缓存自动失效")
    @PreAuthorize("hasAuthority('monitor:view')")
    @PutMapping("/config")
    public Result<Map<String, Object>> update(@RequestParam("kbId") Long kbId,
                                              @RequestBody RagRerankConfigUpdate body) {
        RagRerankConfig config = RagRerankConfig.builder()
                .enabled(body != null && body.enabled())
                .topN(body == null ? 0 : body.topN())
                .build();
        configStore.save(kbId, config);
        writeAudit(kbId, config);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("kbId", kbId);
        data.put("enabled", config.isEnabled());
        data.put("topN", config.getTopN() <= 0 ? properties.getTopN() : config.getTopN());
        return Result.ok("重排配置已更新（该库旧检索缓存已失效）", data);
    }

    /**
     * 删除配置（回到跟随全局）。
     *
     * @param kbId 知识库ID
     * @return 结果
     */
    @Operation(summary = "重置知识库重排配置", description = "删除该库配置，回到跟随全局开关")
    @PreAuthorize("hasAuthority('monitor:view')")
    @org.springframework.web.bind.annotation.DeleteMapping("/config")
    public Result<Map<String, Object>> reset(@RequestParam("kbId") Long kbId) {
        configStore.remove(kbId);
        writeAudit(kbId, null);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("kbId", kbId);
        data.put("configured", false);
        return Result.ok("已重置为跟随全局开关", data);
    }

    /**
     * 写审计（失败不影响主流程）。
     *
     * @param kbId   知识库ID
     * @param config 新配置（null=重置）
     */
    private void writeAudit(Long kbId, RagRerankConfig config) {
        try {
            AuditRecordContext context = new AuditRecordContext();
            context.setModule("RETRIEVAL");
            context.setAction("RAG_RERANK_CONFIG_UPDATE");
            context.setKbId(kbId);
            context.setTargetName(String.valueOf(kbId));
            context.setAfterSnapshot(config == null ? "{\"reset\":true}"
                    : "{\"enabled\":" + config.isEnabled() + ",\"topN\":" + config.getTopN() + "}");
            context.setResult("SUCCESS");
            auditService.recordAsync(context);
        } catch (Exception ex) {
            log.warn("【P3-03】重排配置审计写入失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 配置更新请求体。
     *
     * @param enabled 是否启用
     * @param topN    重排后保留条数（0=用全局默认）
     * @author 企业智能知识库项目组
     */
    public record RagRerankConfigUpdate(boolean enabled, int topN) {
    }
}
