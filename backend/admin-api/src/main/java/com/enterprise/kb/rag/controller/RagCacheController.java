package com.enterprise.kb.rag.controller;

import com.enterprise.kb.audit.dto.AuditRecordContext;
import com.enterprise.kb.audit.service.OperationAuditService;
import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.rag.cache.CacheLegacyCountService;
import com.enterprise.kb.rag.service.RagCacheService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 【P3-02】RAG 检索缓存治理接口（按知识库清理 / 全量清空）。
 *
 * <p><b>权限</b>：复用既有的管理员权限 {@code monitor:view}——需求写的是 {@code kb:manage}，
 * 但本系统权限表中<strong>并不存在</strong>该码，而"不新增权限码"是硬约束；
 * 清缓存属运维/治理类动作，故取监控域的管理员权限（与 P2-18 看板一致）。
 * 两个操作都写入审计日志（模块 {@code RETRIEVAL}、动作 {@code RAG_CACHE_EVICT} / {@code RAG_CACHE_CLEAR_ALL}）。</p>
 *
 * <p><b>为什么需要手工接口</b>：缓存本身有 TTL 与内容指纹两道自动失效，
 * 但在"内容没变但结果不该再用"的场景（例如人工修数据、灰度回滚后想立刻见效）仍需要一个开关，
 * 否则只能等 TTL 到期。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Tag(name = "10-RAG 检索缓存", description = "按知识库清理 / 全量清空检索缓存（仅知识库管理权限）")
@RestController
@RequestMapping("/api/rag/cache")
@RequiredArgsConstructor
public class RagCacheController {

    private final RagCacheService cacheService;

    private final OperationAuditService auditService;

    /**
     * 【P5-02】旧版本缓存 key 的只读清点。
     *
     * <p>为什么用字段注入：本类用 {@code @RequiredArgsConstructor}，加 final 字段会改构造器，
     * 而 P3-20 起的缓存用例里有直接 {@code new} 控制器的写法；字段注入对存量零影响。</p>
     */
    @Autowired(required = false)
    private CacheLegacyCountService legacyCountService;

    /**
     * 按知识库清理检索缓存。
     *
     * @param kbId 知识库ID
     * @return 清理条数
     */
    @Operation(summary = "按知识库清理检索缓存", description = "文档/切片变更后可由业务或运维主动触发；返回清理条数")
    @PreAuthorize("hasAuthority('monitor:view')")
    @DeleteMapping
    public Result<Map<String, Object>> evictByKb(@RequestParam("kbId") Long kbId) {
        long removed = cacheService.evictByKb(kbId);
        writeAudit("RAG_CACHE_EVICT", kbId, removed);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("kbId", kbId);
        data.put("removed", removed);
        return Result.ok("已清理该知识库的检索缓存", data);
    }

    /**
     * 全量清空检索缓存。
     *
     * @return 清理条数
     */
    @Operation(summary = "全量清空检索缓存", description = "清理全部 RAG 检索缓存（含各知识库索引与容量索引）")
    @PreAuthorize("hasAuthority('monitor:view')")
    @DeleteMapping("/all")
    public Result<Map<String, Object>> clearAll() {
        long removed = cacheService.clearAll();
        writeAudit("RAG_CACHE_CLEAR_ALL", null, removed);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("removed", removed);
        return Result.ok("已清空全部检索缓存", data);
    }

    /**
     * 【P5-02】清点指定代际的缓存 key（只读，不做任何删除）。
     *
     * <p><b>为什么只提供"数数"</b>：删除是不可逆动作，放在一次 HTTP 调用里风险太高。
     * 删除统一走 {@code scripts/cache-legacy-purge.sh}（默认 dry-run、`--execute` 才删、
     * 单次上限 1000）。后端只给运维一个"先看清楚有多少"的入口，避免盲删。</p>
     *
     * <p>计数口径为 {@code SCAN} 采样（Redis 无精确前缀计数原语，{@code KEYS} 会阻塞主线程），
     * 响应里的 {@code estimated=true} 与 {@code note} 就是提醒不要当精确值用。</p>
     *
     * @param generation 代际（2=legacy P3-02；3=layer P3-20 起；空/非法回落 2）
     * @param pattern    覆盖前缀（glob，可空）
     * @param limit      样例条数（默认 200，上限 1000）
     * @return 清点结果
     */
    @Operation(summary = "清点旧版本检索缓存 key（只读）",
            description = "按代际/前缀 SCAN 采样统计 key 数量与样例；不做删除，删除请用 scripts/cache-legacy-purge.sh")
    @PreAuthorize("hasAuthority('monitor:view')")
    @GetMapping("/legacy-count")
    public Result<Map<String, Object>> legacyCount(
            @RequestParam(value = "generation", required = false, defaultValue = "2") String generation,
            @RequestParam(value = "pattern", required = false) String pattern,
            @RequestParam(value = "limit", required = false, defaultValue = "200") int limit) {
        if (legacyCountService == null) {
            return Result.ok("清点服务未装配", Map.of());
        }
        return Result.ok("清点完成", legacyCountService.count(generation, pattern, limit));
    }

    /**
     * 写审计（失败不影响主流程）。
     *
     * @param action  动作
     * @param kbId    知识库ID（可空）
     * @param removed 清理条数
     */
    private void writeAudit(String action, Long kbId, long removed) {
        try {
            AuditRecordContext context = new AuditRecordContext();
            context.setModule("RETRIEVAL");
            context.setAction(action);
            context.setKbId(kbId);
            context.setTargetName(kbId == null ? "全部知识库" : String.valueOf(kbId));
            context.setAfterSnapshot("{\"removed\":" + removed + "}");
            context.setResult("SUCCESS");
            auditService.recordAsync(context);
        } catch (Exception ex) {
            log.warn("【P3-02】缓存清理审计写入失败（忽略） | action={} | 原因={}", action, ex.getMessage());
        }
    }
}
