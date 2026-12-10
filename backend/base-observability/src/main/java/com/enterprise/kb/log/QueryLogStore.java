package com.enterprise.kb.log;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 查询日志（阶段8 处理 R-20：查询日志与路由效果离线评估）。
 *
 * <p><b>为什么需要一个独立的日志组件</b>：应用日志是给"人排障"用的，滚动、受日志级别控制、
 * 且无法按用户/来源做聚合；而"路由与 Agent 到底跑得怎么样"需要的是<b>结构化、可聚合</b>的记录。
 * 这里把每次查询落成一条紧凑记录，用 Redis 有界列表承载，既能实时查最近记录，
 * 也能离线统计缓存命中率、来源分布与限流次数。</p>
 *
 * <p><b>三条约束</b>：</p>
 * <ol>
 *     <li><b>有界</b>：{@code LTRIM} 到固定条数 + TTL，Redis 内存不会被日志吃掉；</li>
 *     <li><b>不记录正文</b>：只记查询文本、来源、命中数量与耗时。文档正文属于业务数据，
 *         不进入运维侧日志，避免"为了排查把知识库内容抄一份到日志里"；</li>
 *     <li><b>失败即忽略</b>：日志写入失败绝不能影响用户请求，因此全部 try/catch 并降级为 warn。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class QueryLogStore {

    /** 日志列表 key（左侧为最新） */
    private static final String KEY = "kb:log:query";

    /** 来源标识：RAG 检索接口 */
    public static final String SOURCE_RAG = "rag";

    /** 来源标识：Agent 接口 */
    public static final String SOURCE_AGENT = "agent";

    /** 来源标识：对话接口 */
    public static final String SOURCE_CHAT = "chat";

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    /** 是否启用 */
    @Value("${kb.query-log.enabled:true}")
    private boolean enabled;

    /** 最多保留的条数 */
    @Value("${kb.query-log.max-entries:5000}")
    private int maxEntries;

    /** 日志保留天数 */
    @Value("${kb.query-log.ttl-days:14}")
    private long ttlDays;

    /**
     * 写入一条查询日志。
     *
     * @param entry 日志条目
     */
    public void record(QueryLogEntry entry) {
        if (!enabled || entry == null) {
            return;
        }
        try {
            redisTemplate.opsForList().leftPush(KEY, objectMapper.writeValueAsString(entry));
            redisTemplate.opsForList().trim(KEY, 0, Math.max(1, maxEntries) - 1L);
            redisTemplate.expire(KEY, Duration.ofDays(Math.max(1, ttlDays)));
        } catch (Exception ex) {
            log.warn("查询日志写入失败（忽略，不影响请求） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 读取最近的查询日志（全局）。
     *
     * @param limit 条数
     * @return 日志条目，按时间倒序
     */
    public List<QueryLogEntry> recent(int limit) {
        return read(0, Math.max(1, limit) - 1L);
    }

    /**
     * 读取某个用户最近的查询日志。
     *
     * <p>接口层只暴露这个维度：查询日志里带着提问文本，跨用户可见等同于泄漏业务关注点，
     * 因此"看别人的提问"必须走管理侧通道而不是普通接口。</p>
     *
     * @param userId 用户ID
     * @param limit  条数
     * @return 该用户的日志条目
     */
    public List<QueryLogEntry> recentOf(Long userId, int limit) {
        if (userId == null) {
            return List.of();
        }
        // 多读一些再过滤：日志是全局列表，只按条数截断会漏掉该用户较早的记录
        List<QueryLogEntry> scanned = read(0, Math.max(limit, 200) - 1L);
        return scanned.stream()
                .filter(entry -> Objects.equals(entry.userId(), userId))
                .limit(Math.max(1, limit))
                .toList();
    }

    /**
     * 全局统计（离线评估用：来源分布、缓存命中率、限流次数、平均耗时）。
     *
     * @param scanLimit 参与统计的最大条数
     * @return 统计结果
     */
    public QueryLogStats stats(int scanLimit) {
        List<QueryLogEntry> entries = read(0, Math.max(1, scanLimit) - 1L);
        if (entries.isEmpty()) {
            return new QueryLogStats(0, Map.of(), 0, 0, 0.0);
        }
        Map<String, Long> bySource = entries.stream()
                .collect(Collectors.groupingBy(entry -> entry.source() == null ? "unknown" : entry.source(),
                        Collectors.counting()));
        long cached = entries.stream().filter(QueryLogEntry::cached).count();
        long rateLimited = entries.stream().filter(QueryLogEntry::rateLimited).count();
        double avgElapsed = entries.stream().mapToLong(QueryLogEntry::elapsedMs).average().orElse(0.0);
        return new QueryLogStats(entries.size(), bySource, cached, rateLimited,
                Math.round(avgElapsed * 100d) / 100d);
    }

    /**
     * 从列表尾部读取区间。
     *
     * @param start 起始下标
     * @param end   结束下标
     * @return 解析成功的条目（单条解析失败不影响其余）
     */
    private List<QueryLogEntry> read(long start, long end) {
        try {
            List<String> raw = redisTemplate.opsForList().range(KEY, start, end);
            if (raw == null || raw.isEmpty()) {
                return List.of();
            }
            List<QueryLogEntry> entries = new ArrayList<>(raw.size());
            for (String json : raw) {
                try {
                    entries.add(objectMapper.readValue(json, QueryLogEntry.class));
                } catch (Exception ex) {
                    // 结构变更后旧记录可能解析不了：跳过即可，不能让整批读取失败
                    log.debug("查询日志条目解析失败（跳过） | 原因={}", ex.getMessage());
                }
            }
            return entries;
        } catch (Exception ex) {
            log.warn("查询日志读取失败（返回空） | 原因={}", ex.getMessage());
            return List.of();
        }
    }

    /**
     * 查询日志条目。
     *
     * @param timestamp   发生时间（毫秒）
     * @param userId      用户ID
     * @param username    登录名
     * @param source      来源：rag / agent / chat
     * @param query       查询文本（不含文档正文）
     * @param sessionId   会话ID（对话来源时有值）
     * @param intent      路由意图（RAG 来源时有值）
     * @param strategy    处理策略 / 工具链
     * @param hitCount    命中条数
     * @param cached      是否命中缓存
     * @param rateLimited 是否被限流
     * @param rounds      Agent 轮数
     * @param elapsedMs   耗时（毫秒）
     * @param success     是否成功
     * @param errorCode   失败时的错误码
     * @author 企业智能知识库项目组
     */
    @Builder
    public record QueryLogEntry(long timestamp, Long userId, String username, String source, String query,
                                String sessionId, String intent, String strategy, int hitCount,
                                boolean cached, boolean rateLimited, int rounds, long elapsedMs,
                                boolean success, String errorCode) {

        /**
         * 发生时间（本地时间，便于人读）。
         *
         * @return 时间
         */
        public LocalDateTime time() {
            return LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(timestamp), ZoneId.systemDefault());
        }
    }

    /**
     * 查询日志统计结果。
     *
     * @param total            参与统计的条数
     * @param bySource         按来源分布
     * @param cachedCount      命中缓存的条数
     * @param rateLimitedCount 被限流的条数
     * @param avgElapsedMs     平均耗时（毫秒）
     * @author 企业智能知识库项目组
     */
    public record QueryLogStats(int total, Map<String, Long> bySource, long cachedCount,
                                long rateLimitedCount, double avgElapsedMs) {

        /**
         * 缓存命中率。
         *
         * @return 命中率 [0,1]；无数据时为 0
         */
        public double cacheHitRatio() {
            return total == 0 ? 0.0 : Math.round((double) cachedCount / total * 10000d) / 10000d;
        }

        /**
         * 转成便于接口返回的 map。
         *
         * @return 统计信息
         */
        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("total", total);
            map.put("bySource", bySource);
            map.put("cachedCount", cachedCount);
            map.put("cacheHitRatio", cacheHitRatio());
            map.put("rateLimitedCount", rateLimitedCount);
            map.put("avgElapsedMs", avgElapsedMs);
            return map;
        }
    }
}
