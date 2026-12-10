package com.enterprise.kb.rag.controller;

import com.enterprise.kb.audit.annotation.AuditLog;
import com.enterprise.kb.cache.service.RetrievalCacheSwitchService;
import com.enterprise.kb.common.api.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 【P6-04 任务 5.1】检索缓存运维开关（仅管理员）。
 *
 * <p><b>为什么关缓存要单独做成接口</b>：P6-03 的降级只覆盖"单次缓存异常"，
 * 而当缓存本身持续失真（例如批量导入期间指纹频繁变化、命中率接近 0）时，
 * 运维需要一个"立刻停用"的开关，而不是等下一次发布改配置。</p>
 *
 * <p><b>为什么写审计</b>：关缓存会改变检索耗时与命中率的观测曲线，
 * 事后看板上"延迟变高/命中率归零"必须能追到"某人在某时关了缓存"，
 * 否则会被误判成性能回归。</p>
 *
 * <p><b>权限为什么复用 {@code rag:vector:rebuild}</b>：这一族运维开关已在
 * {@code db/36} 里只授 ROLE_ADMIN；新增独立权限码需要迁移与前端联动，
 * 与本轮"不新增业务模块、只做加固"的定位不符。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag(name = "20-检索缓存运维", description = "检索缓存总开关（仅管理员）")
@Slf4j
@Validated
@RestController
@RequestMapping("/api/rag/retrieval/cache")
public class RetrievalCacheOpsController {

    @Autowired(required = false)
    private RetrievalCacheSwitchService cacheSwitchService;

    /**
     * 当前缓存开关状态。
     *
     * @return 状态视图
     */
    @Operation(summary = "检索缓存开关状态", description = "返回运行期开关、配置默认值、最近变更原因与变更次数")
    @GetMapping("/status")
    @PreAuthorize("hasAuthority('rag:vector:rebuild')")
    public Result<Map<String, Object>> status() {
        if (cacheSwitchService == null) {
            return Result.ok("检索缓存开关未装配", Map.of("assembled", false));
        }
        Map<String, Object> view = new LinkedHashMap<>(cacheSwitchService.snapshot());
        view.put("assembled", true);
        return Result.ok(view);
    }

    /**
     * 切换缓存开关（运行期生效，不持久化）。
     *
     * @param enabled 目标值
     * @param reason  变更原因（写审计）
     * @return 变更前后状态
     */
    @Operation(summary = "切换检索缓存开关", description = "运行期启停检索缓存；记录参数与前后状态到审计，重启后回到配置默认值")
    @PostMapping("/switch")
    @PreAuthorize("hasAuthority('rag:vector:rebuild')")
    @AuditLog(module = "CACHE", action = "RETRIEVAL_CACHE_SWITCH")
    public Result<Map<String, Object>> switchCache(
            @RequestParam("enabled") boolean enabled,
            @RequestParam(value = "reason", required = false, defaultValue = "manual") String reason) {
        if (cacheSwitchService == null) {
            return Result.ok("检索缓存开关未装配", Map.of("assembled", false));
        }
        Map<String, Object> before = cacheSwitchService.snapshot();
        boolean previous = cacheSwitchService.setEnabled(enabled, reason);
        Map<String, Object> after = cacheSwitchService.snapshot();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("previous", previous);
        data.put("current", enabled);
        data.put("reason", reason);
        data.put("state", after);
        return Result.ok(enabled ? "检索缓存已启用" : "检索缓存已关闭", data);
    }

}
