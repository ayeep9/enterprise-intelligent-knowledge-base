package com.enterprise.kb.auth.store;

import com.enterprise.kb.auth.config.JwtProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 账号令牌代际存储（Redis）—— 让"登出 / 重新登录"能立即失效旧令牌。
 *
 * <p><b>解决什么问题</b>：JWT 是无状态的，服务端不保存会话，因此原先登出只是前端丢弃令牌，
 * <b>旧令牌在过期前依然可以访问全部接口</b>。在共享电脑上"登出后换账号"时，
 * 上一个账号（例如管理员）的令牌仍可被复用，属于会话上下文残留导致的越权风险。</p>
 *
 * <p><b>数据结构</b></p>
 * <pre>
 *   kb:auth:gen:{userId}   String  当前令牌代际（单调递增整数）
 * </pre>
 *
 * <p><b>为什么用"代际"而不是"令牌黑名单"</b>：黑名单要给每个令牌存一条记录并逐条比对，
 * 键数量随登录次数增长，还要单独处理"令牌过期后清理"；代际只占每用户一个键，
 * 登录/登出时 {@code INCR} 一次，旧令牌因代际不匹配而<b>整体失效</b>。
 * 代价是同一账号在其它设备上的会话会被一并下线——这正是"账号切换/登出必须清空上下文"的语义。</p>
 *
 * <p><b>所有 key 都带 TTL</b>（项目约定，Redis 淘汰策略为 {@code volatile-lru}）：
 * 代际键的有效期 = 令牌有效期 + 5 分钟余量，令牌本身过期后该键也不再需要。</p>
 *
 * <p><b>Redis 不可用时的取舍</b>：读写失败只记警告并按"无代际约束"处理（返回 0），
 * 不抛异常、不影响登录与鉴权——与限流 fail-open 的取舍一致：
 * 安全兜底不能把整个系统变成不可登录；代价是这段时间内登出无法立即失效旧令牌。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AuthSessionStore {

    /** 代际键前缀 */
    private static final String GENERATION_KEY_PREFIX = "kb:auth:gen:";

    /** 代际键比令牌有效期多保留的余量（秒） */
    private static final long TTL_MARGIN_SECONDS = 300L;

    private final StringRedisTemplate redisTemplate;

    private final JwtProperties jwtProperties;

    /**
     * 读取用户当前令牌代际。
     *
     * @param userId 用户ID
     * @return 当前代际；键不存在（从未登录/已过期）或 Redis 不可用时返回 0
     */
    public long currentGeneration(Long userId) {
        if (userId == null) {
            return 0L;
        }
        try {
            String raw = redisTemplate.opsForValue().get(generationKey(userId));
            return (raw == null || raw.isBlank()) ? 0L : Long.parseLong(raw);
        } catch (Exception ex) {
            log.warn("读取令牌代际失败，本次按无代际约束处理 | userId={} | 原因={}", userId, ex.getMessage());
            return 0L;
        }
    }

    /**
     * 递增令牌代际：登录成功与登出都要调用，使此前签发的所有令牌立即失效。
     *
     * @param userId 用户ID
     * @return 递增后的代际；Redis 不可用时返回 0（表示未建立代际约束）
     */
    public long rotate(Long userId) {
        if (userId == null) {
            return 0L;
        }
        try {
            Long generation = redisTemplate.opsForValue().increment(generationKey(userId));
            redisTemplate.expire(generationKey(userId), generationTtl());
            return generation == null ? 0L : generation;
        } catch (Exception ex) {
            log.warn("递增令牌代际失败，旧令牌本次不会被强制失效 | userId={} | 原因={}", userId, ex.getMessage());
            return 0L;
        }
    }

    /**
     * 代际键 TTL：令牌有效期 + 余量。
     *
     * @return 有效期
     */
    private Duration generationTtl() {
        long minutes = Math.max(1L, jwtProperties.getExpireMinutes());
        return Duration.ofMinutes(minutes).plusSeconds(TTL_MARGIN_SECONDS);
    }

    /**
     * 代际键。
     *
     * @param userId 用户ID
     * @return Redis key
     */
    private String generationKey(Long userId) {
        return GENERATION_KEY_PREFIX + userId;
    }
}
