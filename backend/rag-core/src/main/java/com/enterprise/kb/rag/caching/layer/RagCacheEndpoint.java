package com.enterprise.kb.rag.caching.layer;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.boot.actuate.endpoint.annotation.Selector;
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 缓存运维端点（P3-21 布隆防护 + P3-22 Redis 熔断）。
 *
 * <p>路径形态：</p>
 * <ul>
 *   <li>{@code GET  /actuator/cache/bloom/stat}（只读）</li>
 *   <li>{@code POST /actuator/cache/bloom/rebuild}（手动重建）</li>
 *   <li>{@code GET  /actuator/cache/circuit/stat}（只读熔断状态）</li>
 *   <li>{@code POST /actuator/cache/circuit/reset}（人工复位熔断器）</li>
 * </ul>
 *
 * <p>实现要点（Boot 4 Actuator 的坑，P3-20 已踩过一次，这里沿用同一套写法）：</p>
 * <ul>
 *   <li>多级路径只能用 {@code @Selector(match = Selector.Match.ALL_REMAINING)} 一个参数接收，
 *       其值是逗号拼接串（例如 {@code "bloom,stat"}），必须自己还原成 {@code bloom/stat} 再比对；</li>
 *   <li>非必填参数必须标 {@code org.springframework.lang.Nullable}（jspecify 的 {@code @Nullable} 无效），
 *       否则 Actuator 会把它们当必填参数，直接抛 {@code Missing parameters}（表现为 HTTP 200 + code=10002）。</li>
 * </ul>
 *
 * <p>鉴权：沿用既有 Actuator 安全体系（{@code SecurityConfig} 只放行 health/prometheus），
 * 因此本端点需要运维账号的 JWT。</p>
 */
@Slf4j
@Component
@Endpoint(id = "cache")
@RequiredArgsConstructor
public class RagCacheEndpoint {

    private static final String BLOOM_STAT = "bloom/stat";
    private static final String BLOOM_REBUILD = "bloom/rebuild";
    private static final String CIRCUIT_STAT = "circuit/stat";
    private static final String CIRCUIT_RESET = "circuit/reset";
    private static final String MANUAL = "manual";

    private final RagCacheBloomService bloomService;

    private final RagCacheCircuitBreakerService circuitBreakerService;

    /**
     * 只读操作：{@code GET /actuator/cache/bloom/stat} 与 {@code GET /actuator/cache/circuit/stat}。
     *
     * @param name 子路径（{@code ALL_REMAINING} 返回逗号串）
     * @return 对应子资源的运行状态；未知子路径返回 status=fail
     */
    @ReadOperation
    public Map<String, Object> read(@Selector(match = Selector.Match.ALL_REMAINING) String name) {
        String path = normalize(name);
        if (BLOOM_STAT.equals(path)) {
            return bloomService.stats();
        }
        if (CIRCUIT_STAT.equals(path)) {
            return circuitBreakerService.snapshot();
        }
        log.warn("【P3-22】未知的缓存只读端点子路径 | 实际={}", path);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "fail");
        result.put("message", "未知的只读子路径，仅支持 bloom/stat 与 circuit/stat，实际=" + path);
        return result;
    }

    /**
     * 写操作：{@code POST /actuator/cache/bloom/rebuild} 与 {@code POST /actuator/cache/circuit/reset}。
     *
     * <p>手动重建布隆过滤器与人工复位熔断器共用同一个写入口，靠子路径区分。</p>
     *
     * @param name   子路径（{@code ALL_REMAINING} 返回逗号串）
     * @param reason 触发原因（可选，缺省 manual）
     * @return 操作结果与最新状态
     */
    @WriteOperation
    public Map<String, Object> write(@Selector(match = Selector.Match.ALL_REMAINING) String name,
                                     @Nullable String reason) {
        String path = normalize(name);
        String trigger = (reason == null || reason.isBlank()) ? MANUAL : reason.trim();
        if (BLOOM_REBUILD.equals(path)) {
            String status = bloomService.rebuild(trigger);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("status", status);
            result.put("reason", trigger);
            result.put("stats", bloomService.stats());
            return result;
        }
        if (CIRCUIT_RESET.equals(path)) {
            String state = circuitBreakerService.reset(trigger).name();
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("status", "success");
            result.put("reason", trigger);
            result.put("state", state);
            result.put("stats", circuitBreakerService.snapshot());
            return result;
        }
        log.warn("【P3-22】未知的缓存写端点子路径 | 实际={}", path);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "fail");
        result.put("message", "未知的写操作，仅支持 bloom/rebuild 与 circuit/reset，实际=" + path);
        return result;
    }

    /**
     * 把 {@code ALL_REMAINING} 的逗号串还原成斜杠路径。
     *
     * @param name 原始 selector 值
     * @return 规范化路径（无前导斜杠）
     */
    private String normalize(String name) {
        if (name == null) {
            return "";
        }
        String trimmed = name.replace(",", "/").trim();
        while (trimmed.startsWith("/")) {
            trimmed = trimmed.substring(1);
        }
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }
}
