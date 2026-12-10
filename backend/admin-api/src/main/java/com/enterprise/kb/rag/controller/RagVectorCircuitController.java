package com.enterprise.kb.rag.controller;

import com.enterprise.kb.audit.dto.AuditRecordContext;
import com.enterprise.kb.audit.service.OperationAuditService;
import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.rag.circuit.RagCircuitConfig;
import com.enterprise.kb.rag.circuit.RagCircuitConfigStore;
import com.enterprise.kb.rag.circuit.RagCircuitProperties;
import com.enterprise.kb.rag.service.RagVectorCircuitService;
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
 * 【P3-06】知识库向量熔断重试配置接口（读取 / 更新 / 重置）。
 *
 * <p><b>权限</b>：复用既有管理员权限 {@code monitor:view}（<b>不新增权限码</b>）；
 * 写操作写审计（模块 {@code RETRIEVAL}、动作 {@code RAG_VECTOR_CIRCUIT_CONFIG_UPDATE}）。</p>
 *
 * <p><b>存储</b>：Redis {@code kb:rag:circuit:cfg:{kbId}}（<b>不新增表/无 DDL</b>）；
 * 配置变更会改变熔断重试策略指纹 → P3-02 缓存 key 变化 → 旧缓存自动失效。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Tag(name = "14-RAG 向量熔断配置", description = "知识库级向量调用熔断与重试配置（仅管理员）")
@RestController
@RequestMapping("/api/rag/circuit")
@RequiredArgsConstructor
public class RagVectorCircuitController {

    private final RagCircuitProperties properties;

    private final RagCircuitConfigStore configStore;

    private final RagVectorCircuitService circuitService;

    private final OperationAuditService auditService;

    /**
     * 读取知识库熔断配置（含当前熔断状态）。
     *
     * @param kbId 知识库ID
     * @return 配置视图
     */
    @Operation(summary = "读取知识库熔断配置", description = "未单独配置时 enabled 跟随全局；同时返回当前熔断状态")
    @PreAuthorize("hasAuthority('monitor:view')")
    @GetMapping("/config")
    public Result<Map<String, Object>> config(@RequestParam("kbId") Long kbId) {
        RagCircuitConfig config = configStore.get(kbId).orElse(null);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("kbId", kbId);
        data.put("globalEnabled", properties.isEnabled());
        data.put("configured", config != null);
        data.put("enabled", config == null ? properties.isEnabled() : config.isEnabled());
        data.put("maxRetries", config == null || config.getMaxRetries() < 0
                ? properties.getMaxRetries() : config.getMaxRetries());
        data.put("windowSize", config == null || config.getWindowSize() <= 0
                ? properties.getWindowSize() : config.getWindowSize());
        data.put("failureRateThreshold", config == null || config.getFailureRateThreshold() <= 0
                ? properties.getFailureRateThreshold() : config.getFailureRateThreshold());
        data.put("cooldownMs", config == null || config.getCooldownMs() <= 0
                ? properties.getCooldownMs() : config.getCooldownMs());
        data.put("circuitState", circuitService.state(kbId));
        return Result.ok(data);
    }

    /**
     * 更新知识库熔断配置。
     *
     * @param kbId 知识库ID
     * @param body 配置
     * @return 保存后的配置视图
     */
    @Operation(summary = "更新知识库熔断配置", description = "更新后熔断重试策略指纹变化，该库旧检索缓存自动失效")
    @PreAuthorize("hasAuthority('monitor:view')")
    @PutMapping("/config")
    public Result<Map<String, Object>> update(@RequestParam("kbId") Long kbId,
                                              @RequestBody CircuitConfigUpdate body) {
        RagCircuitConfig config = RagCircuitConfig.builder()
                .enabled(body != null && body.enabled())
                .maxRetries(body == null ? -1 : body.maxRetries())
                .windowSize(body == null ? 0 : body.windowSize())
                .failureRateThreshold(body == null ? 0D : body.failureRateThreshold())
                .cooldownMs(body == null ? 0L : body.cooldownMs())
                .build();
        configStore.save(kbId, config);
        writeAudit(kbId, config);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("kbId", kbId);
        data.put("enabled", config.isEnabled());
        data.put("maxRetries", config.getMaxRetries());
        data.put("windowSize", config.getWindowSize());
        data.put("failureRateThreshold", config.getFailureRateThreshold());
        data.put("cooldownMs", config.getCooldownMs());
        data.put("circuitState", circuitService.state(kbId));
        return Result.ok("熔断配置已更新（该库旧检索缓存已失效）", data);
    }

    /**
     * 重置为跟随全局。
     *
     * @param kbId 知识库ID
     * @return 结果
     */
    @Operation(summary = "重置知识库熔断配置", description = "删除该库配置，回到跟随全局熔断重试参数")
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
    private void writeAudit(Long kbId, RagCircuitConfig config) {
        try {
            AuditRecordContext context = new AuditRecordContext();
            context.setModule("RETRIEVAL");
            context.setAction("RAG_VECTOR_CIRCUIT_CONFIG_UPDATE");
            context.setKbId(kbId);
            context.setTargetName(String.valueOf(kbId));
            context.setAfterSnapshot(config == null ? "{\"reset\":true}"
                    : "{\"enabled\":" + config.isEnabled() + ",\"maxRetries\":" + config.getMaxRetries()
                    + ",\"windowSize\":" + config.getWindowSize() + ",\"failureRateThreshold\":"
                    + config.getFailureRateThreshold() + ",\"cooldownMs\":" + config.getCooldownMs() + "}");
            context.setResult("SUCCESS");
            auditService.recordAsync(context);
        } catch (Exception ex) {
            log.warn("【P3-06】熔断配置审计写入失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 配置更新请求体。
     *
     * @param enabled              是否启用
     * @param maxRetries           最大重试次数（-1=全局默认）
     * @param windowSize           滑动窗口大小（0=全局默认）
     * @param failureRateThreshold 失败率阈值（0=全局默认）
     * @param cooldownMs           冷却时长（0=全局默认）
     * @author 企业智能知识库项目组
     */
    public record CircuitConfigUpdate(boolean enabled, int maxRetries, int windowSize,
                                      double failureRateThreshold, long cooldownMs) {
    }
}
