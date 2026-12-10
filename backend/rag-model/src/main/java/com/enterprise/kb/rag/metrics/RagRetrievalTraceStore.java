package com.enterprise.kb.rag.metrics;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Builder;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 【P3-01】检索链路详细日志（可选落地 Redis，不建新表）。
 *
 * <p><b>与 {@code QueryLogStore} 的分工</b>：那里记录"路由判得准不准"（query/intent/策略/命中数），
 * 这里记录"这一跳到底召回了什么、被权限剔除了什么、各阶段花了多久、大约消耗多少 token"，
 * 用于回答"为什么这次没搜到/为什么慢/有没有越权分片被兜底拦住"。</p>
 *
 * <p><b>三条硬约束</b>：</p>
 * <ol>
 *     <li><b>全部字段截断</b>：query ≤ {@value #QUERY_MAX} 字符、召回/剔透明细各 ≤ {@value #LIST_MAX} 条，
 *         避免把知识库正文与超长查询整段抄进日志；</li>
 *     <li><b>有界</b>：Redis 有界列表（默认 500 条）+ TTL，日志不会吃内存；</li>
 *     <li><b>失败即忽略</b>：写日志异常绝不影响检索。</li>
 * </ol>
 *
 * <p>开关：{@code kb.rag.trace.enabled}（默认 true）、{@code kb.rag.trace.max-entries}（默认 500）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagRetrievalTraceStore {

    /** 详细日志的 Redis key（左侧为最新） */
    private static final String KEY = "kb:log:rag-retrieval";

    /** 查询文本最大保留字符数 */
    public static final int QUERY_MAX = 200;

    /** 召回/剔透明细最大保留条数 */
    public static final int LIST_MAX = 20;

    /** 单条正文摘要最大字符数 */
    public static final int CONTENT_SNIPPET_MAX = 60;

    private final StringRedisTemplate redisTemplate;

    private final ObjectMapper objectMapper;

    /** 是否启用 */
    @Value("${kb.rag.trace.enabled:true}")
    private boolean enabled;

    /** 保留条数 */
    @Value("${kb.rag.trace.max-entries:500}")
    private long maxEntries;

    /** 保留时长（小时） */
    @Value("${kb.rag.trace.ttl-hours:72}")
    private long ttlHours;

    /**
     * 记录一条检索链路明细。
     *
     * @param entry 明细（字段由调用方填充，写入前统一截断）
     */
    public void record(TraceEntry entry) {
        if (!enabled) {
            return;
        }
        try {
            String json = objectMapper.writeValueAsString(sanitize(entry));
            redisTemplate.opsForList().leftPush(KEY, json);
            long keep = Math.max(1, maxEntries);
            redisTemplate.opsForList().trim(KEY, 0, keep - 1);
            redisTemplate.expire(KEY, Duration.ofHours(Math.max(1, ttlHours)));
        } catch (Exception ex) {
            log.warn("【P3-01】检索明细日志写入失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 读取最近若干条检索明细（运维排查用）。
     *
     * @param limit 条数
     * @return JSON 字符串列表
     */
    public List<String> recent(int limit) {
        try {
            List<String> values = redisTemplate.opsForList().range(KEY, 0, Math.max(0, limit - 1));
            return values == null ? List.of() : values;
        } catch (Exception ex) {
            log.warn("【P3-01】检索明细日志读取失败（忽略） | 原因={}", ex.getMessage());
            return List.of();
        }
    }

    /**
     * 截断入库：查询文本、召回/剔透明细与各自的正文摘要。
     *
     * @param entry 原始明细
     * @return 截断后的明细副本
     */
    private TraceEntry sanitize(TraceEntry entry) {
        return TraceEntry.builder()
                .timestamp(entry.getTimestamp())
                .userId(entry.getUserId())
                .username(entry.getUsername())
                .query(truncate(entry.getQuery(), QUERY_MAX))
                .queryLength(entry.getQueryLength())
                .intent(entry.getIntent())
                .strategy(entry.getStrategy())
                .status(entry.getStatus())
                .searchedKbIds(entry.getSearchedKbIds())
                .kbScopeSize(entry.getKbScopeSize())
                .recalledCount(entry.getRecalledCount())
                .filteredCount(entry.getFilteredCount())
                .contextCount(entry.getContextCount())
                .estimatedTokens(entry.getEstimatedTokens())
                .totalMs(entry.getTotalMs())
                .vectorMs(entry.getVectorMs())
                .rerankMs(entry.getRerankMs())
                .permissionMs(entry.getPermissionMs())
                .recalled(limitList(entry.getRecalled()))
                .filtered(limitList(entry.getFiltered()))
                .build();
    }

    /**
     * 只保留前 {@value #LIST_MAX} 条明细，并截断每条正文摘要。
     *
     * @param details 明细
     * @return 截断后的明细
     */
    private List<String> limitList(List<String> details) {
        if (details == null || details.isEmpty()) {
            return List.of();
        }
        return details.stream().limit(LIST_MAX).map(item -> truncate(item, CONTENT_SNIPPET_MAX * 3))
                .collect(Collectors.toList());
    }

    /**
     * 计算检索上下文的估算 token 消耗。
     *
     * <p><b>估算口径</b>（不引入分词器依赖，误差可接受且口径稳定）：
     * 中日韩字符按 1 token/字，其余字符按 4 字符/token，向上取整。</p>
     *
     * @param texts 文本片段
     * @return 估算 token 数
     */
    public static int estimateTokens(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return 0;
        }
        long cjk = 0;
        long other = 0;
        for (String text : texts) {
            if (text == null) {
                continue;
            }
            for (int i = 0; i < text.length(); i++) {
                char ch = text.charAt(i);
                if (ch >= 0x2E80 && ch <= 0x9FFF) {
                    cjk++;
                } else {
                    other++;
                }
            }
        }
        return (int) (cjk + (other + 3) / 4);
    }

    /**
     * 截断文本。
     *
     * @param text 原文
     * @param max  最大长度
     * @return 截断后的文本
     */
    private static String truncate(String text, int max) {
        if (text == null) {
            return null;
        }
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }

    /**
     * 检索链路明细（结构固定，便于离线聚合）。
     *
     * @author 企业智能知识库项目组
     */
    @Getter
    @Builder
    public static class TraceEntry {

        /** 时间戳（毫秒） */
        private final Long timestamp;

        /** 用户ID */
        private final Long userId;

        /** 用户名 */
        private final String username;

        /** 查询文本（入库前截断） */
        private final String query;

        /** 查询原始字符数（截断不丢长度信息） */
        private final Integer queryLength;

        /** 意图 */
        private final String intent;

        /** 检索策略 */
        private final String strategy;

        /** 状态（success / empty / vector_error / permission_denied） */
        private final String status;

        /** 实际检索范围 */
        private final List<Long> searchedKbIds;

        /** 可见知识库数量 */
        private final Integer kbScopeSize;

        /** 召回分片数 */
        private final Integer recalledCount;

        /** 权限剔除分片数 */
        private final Integer filteredCount;

        /** 最终上下文分片数 */
        private final Integer contextCount;

        /** 估算 token 消耗 */
        private final Integer estimatedTokens;

        /** 总耗时 */
        private final Long totalMs;

        /** 向量召回耗时 */
        private final Long vectorMs;

        /** 重排耗时 */
        private final Long rerankMs;

        /** 权限过滤耗时 */
        private final Long permissionMs;

        /** 召回明细（chunkId/docId/kbId/score，不含正文） */
        private final List<String> recalled;

        /** 剔除明细（原因） */
        private final List<String> filtered;
    }
}
