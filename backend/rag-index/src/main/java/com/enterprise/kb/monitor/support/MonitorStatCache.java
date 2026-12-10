package com.enterprise.kb.monitor.support;

import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.monitor.config.MonitorProperties;
import com.enterprise.kb.monitor.dto.MonitorCacheMeta;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 【P2-18】监控统计的 Redis 短期聚合缓存（含降级兜底）。
 *
 * <p><b>两级 key</b>：</p>
 * <pre>
 *   kb:monitor:cache:{name}[:{variant}]   正常缓存，TTL = kb.monitor.cache-ttl-seconds（默认 5 分钟）
 *   kb:monitor:last:{name}[:{variant}]    "上次成功结果"，TTL 默认 24 小时，仅用于降级
 * </pre>
 *
 * <p><b>为什么需要"上次成功结果"这一级</b>：只做 5 分钟缓存的话，
 * 一旦数据库/依赖出问题，看板立刻变成一片错误——而运维最需要看板的时刻恰恰就是故障时刻。
 * 因此实时统计失败时回退到"最近一次成功结果"，并在响应里把 {@code stale=true} 与失败原因一起返回：
 * <b>给旧数据 + 明确标注</b>，远好过给空白页。</p>
 *
 * <p><b>Redis 不可用时的行为</b>：读写缓存异常一律按"未命中/写入失败"处理，
 * 统计接口退化为实时计算（仍然可用），即缓存故障不影响看板本身——与全项目
 * "缓存是加速手段、不是数据来源"的取舍一致。</p>
 *
 * <p><b>为什么 key 里带 variant</b>：解析/死信统计支持时间范围，
 * 不同范围必须各自缓存，否则会把 A 范围的数字当成 B 范围的结果返回。
 * variant 用参数摘要的短哈希，避免超长 key 与特殊字符。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MonitorStatCache {

    /** 正常缓存 key 前缀 */
    public static final String FRESH_PREFIX = "kb:monitor:cache:";

    /** 降级兜底 key 前缀（"上次成功结果"） */
    public static final String LAST_PREFIX = "kb:monitor:last:";

    /** 总览统计缓存名 */
    public static final String NAME_OVERVIEW = "overview";

    /** 解析统计缓存名 */
    public static final String NAME_PARSE_STAT = "parse-stat";

    /** 死信统计缓存名 */
    public static final String NAME_DL_STAT = "dl-stat";

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final MonitorProperties properties;

    /**
     * 读缓存 → 未命中则实时计算 → 写缓存；计算失败则降级返回上次成功结果。
     *
     * @param name    统计名（如 {@code overview}）
     * @param variant 变体（如时间范围摘要；无变体传 null）
     * @param type    负载类型
     * @param loader   实时计算逻辑
     * @param <T>     负载类型
     * @return 数据 + 缓存元信息
     */
    public <T> Entry<T> getOrLoad(String name, String variant, Class<T> type, Supplier<T> loader) {
        String key = buildKey(name, variant);
        if (!properties.isCacheEnabled()) {
            // 缓存总开关关闭：始终实时计算（排查"看到的是缓存还是实时值"时使用）
            return new Entry<>(loader.get(), MonitorCacheMeta.disabled());
        }

        Optional<Envelope<T>> cached = read(FRESH_PREFIX + key, type);
        if (cached.isPresent()) {
            Envelope<T> envelope = cached.get();
            log.debug("监控统计命中缓存 | key={} | 生成时间={}", key, envelope.generatedAt());
            return new Entry<>(envelope.data(),
                    MonitorCacheMeta.cached(FRESH_PREFIX + key, envelope.generatedAt()));
        }

        try {
            T value = loader.get();
            LocalDateTime now = LocalDateTime.now();
            write(FRESH_PREFIX + key, value, properties.getCacheTtlSeconds());
            write(LAST_PREFIX + key, value, properties.getLastGoodTtlSeconds());
            return new Entry<>(value, MonitorCacheMeta.fresh(FRESH_PREFIX + key, now));
        } catch (Exception ex) {
            log.error("监控统计实时计算失败，尝试降级返回上次成功结果 | key={} | 原因={}", key, ex.getMessage(), ex);
            Optional<Envelope<T>> lastGood = read(LAST_PREFIX + key, type);
            if (lastGood.isPresent()) {
                return new Entry<>(lastGood.get().data(),
                        MonitorCacheMeta.degraded(LAST_PREFIX + key, ex.getMessage()));
            }
            // 既算不出来、又没有历史结果：只能如实报错（由全局异常处理转成 10002）
            throw new BusinessException(ResultCode.SYSTEM_ERROR,
                    "监控统计查询失败且无可用缓存：" + ex.getMessage());
        }
    }

    /**
     * 计算带时间范围的缓存变体标识。
     *
     * @param start 起始时间（可空）
     * @param end   结束时间（可空）
     * @return 变体标识；两端都为空时返回 {@code all}
     */
    public String variantOf(LocalDateTime start, LocalDateTime end) {
        if (start == null && end == null) {
            return "all";
        }
        return sha256("s=" + start + "|e=" + end).substring(0, 16);
    }

    /**
     * 构造正常缓存的完整 key（供运维/测试核对与清理）。
     *
     * @param name    统计名
     * @param variant 变体（可空）
     * @return Redis key
     */
    public String freshKey(String name, String variant) {
        return FRESH_PREFIX + buildKey(name, variant);
    }

    /**
     * 构造降级兜底缓存的完整 key。
     *
     * @param name    统计名
     * @param variant 变体（可空）
     * @return Redis key
     */
    public String lastKey(String name, String variant) {
        return LAST_PREFIX + buildKey(name, variant);
    }

    // ==================================================================
    // 内部实现
    // ==================================================================

    /**
     * 拼装 key 主体。
     *
     * @param name    统计名
     * @param variant 变体（可空）
     * @return key 主体
     */
    private String buildKey(String name, String variant) {
        return variant == null || variant.isBlank() ? name : name + ":" + variant;
    }

    /**
     * 读取缓存（异常按未命中处理）。
     *
     * @param key  完整 key
     * @param type 负载类型
     * @param <T>  负载类型
     * @return 缓存信封
     */
    @SuppressWarnings("unchecked")
    private <T> Optional<Envelope<T>> read(String key, Class<T> type) {
        try {
            String json = redisTemplate.opsForValue().get(key);
            if (json == null || json.isBlank()) {
                return Optional.empty();
            }
            JavaType javaType = objectMapper.getTypeFactory().constructParametricType(Envelope.class, type);
            Envelope<T> envelope = (Envelope<T>) objectMapper.readValue(json, javaType);
            if (envelope == null || envelope.data() == null) {
                return Optional.empty();
            }
            return Optional.of(envelope);
        } catch (Exception ex) {
            log.warn("监控统计缓存读取失败（按未命中处理） | key={} | 原因={}", key, ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 写入缓存（失败只记日志，不影响本次响应）。
     *
     * @param key        完整 key
     * @param value      负载
     * @param ttlSeconds 有效期（秒）
     */
    private void write(String key, Object value, long ttlSeconds) {
        try {
            Envelope<Object> envelope = new Envelope<>(LocalDateTime.now(), value);
            redisTemplate.opsForValue().set(key, objectMapper.writeValueAsString(envelope),
                    Duration.ofSeconds(Math.max(1L, ttlSeconds)));
        } catch (Exception ex) {
            log.warn("监控统计缓存写入失败（忽略，本次响应不受影响） | key={} | 原因={}", key, ex.getMessage());
        }
    }

    /**
     * SHA-256 摘要（短哈希用于 key 变体）。
     *
     * @param text 文本
     * @return 十六进制摘要
     */
    private String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder builder = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                builder.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return builder.toString();
        } catch (NoSuchAlgorithmException ex) {
            return Integer.toHexString(text.hashCode());
        }
    }

    /**
     * 缓存信封：数据 + 生成时间。
     *
     * <p>把生成时间一起存进 Redis，命中缓存时才能如实回答"这个数字是什么时候算的"；
     * 只存负载本身的话，命中路径拿不到时间，前端只能显示"刚刚"（误导）。</p>
     *
     * @param generatedAt 生成时间
     * @param data        负载
     * @param <T>         负载类型
     */
    public record Envelope<T>(LocalDateTime generatedAt, T data) {
    }

    /**
     * 读取结果：负载 + 缓存元信息。
     *
     * @param data 负载
     * @param meta 元信息
     * @param <T>  负载类型
     */
    public record Entry<T>(T data, MonitorCacheMeta meta) {
    }
}
