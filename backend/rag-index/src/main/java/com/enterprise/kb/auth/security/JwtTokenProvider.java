package com.enterprise.kb.auth.security;

import com.enterprise.kb.auth.config.JwtProperties;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtBuilder;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;

/**
 * JWT 令牌的生成与解析。
 *
 * <p>职责单一：只负责令牌本身，不查数据库、不碰 Spring Security 上下文。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class JwtTokenProvider {

    /** HS256 要求的最小密钥字节数 */
    private static final int MIN_SECRET_BYTES = 32;

    /** 自定义声明：登录名 */
    private static final String CLAIM_USERNAME = "username";

    /**
     * 自定义声明：令牌代际（见 {@code AuthSessionStore}）。
     *
     * <p>登出/重新登录时服务端把代际 +1，携带旧代际的令牌随即失效——
     * 这是"JWT 无状态"与"登出必须立即生效"之间的折中实现。</p>
     */
    private static final String CLAIM_GENERATION = "gen";

    /** 未携带代际声明的令牌（兼容早期签发的令牌与单测直接签发的令牌） */
    public static final long NO_GENERATION = -1L;

    private final JwtProperties properties;
    private final SecretKey secretKey;

    public JwtTokenProvider(JwtProperties properties) {
        this.properties = properties;
        byte[] secretBytes = properties.getSecret() == null
                ? new byte[0]
                : properties.getSecret().getBytes(StandardCharsets.UTF_8);
        // 启动即校验：密钥过短会导致 jjwt 在运行期才抛异常，属于"部署后才炸"的隐患
        if (secretBytes.length < MIN_SECRET_BYTES) {
            throw new IllegalStateException(
                    "kb.jwt.secret 长度不足 " + MIN_SECRET_BYTES + " 字节，无法用于 HS256 签名，请检查配置");
        }
        this.secretKey = Keys.hmacShaKeyFor(secretBytes);
    }

    /**
     * 生成访问令牌（不带代际声明，仅用于兼容既有调用与单测）。
     *
     * @param userId   用户ID（放入 subject）
     * @param username 登录名（放入自定义声明，便于日志排查）
     * @return JWT 字符串
     */
    public String generateToken(Long userId, String username) {
        return generateToken(userId, username, NO_GENERATION);
    }

    /**
     * 生成带代际声明的访问令牌。
     *
     * @param userId     用户ID（放入 subject）
     * @param username   登录名（放入自定义声明，便于日志排查）
     * @param generation 令牌代际；小于 0 表示不写入该声明
     * @return JWT 字符串
     */
    public String generateToken(Long userId, String username, long generation) {
        Instant now = Instant.now();
        Instant expiration = now.plus(properties.getExpireMinutes(), ChronoUnit.MINUTES);
        JwtBuilder builder = Jwts.builder()
                .issuer(properties.getIssuer())
                .subject(String.valueOf(userId))
                .claim(CLAIM_USERNAME, username)
                .issuedAt(Date.from(now))
                .expiration(Date.from(expiration));
        if (generation >= 0) {
            builder.claim(CLAIM_GENERATION, generation);
        }
        return builder.signWith(secretKey).compact();
    }

    /**
     * 读取令牌代际。
     *
     * @param token JWT 字符串
     * @return 代际；令牌不含该声明时返回 {@link #NO_GENERATION}
     */
    public long getGeneration(String token) {
        Object raw = parseClaims(token).get(CLAIM_GENERATION);
        // JSON 数字反序列化后可能是 Integer 也可能是 Long，统一按 Number 取值
        return raw instanceof Number number ? number.longValue() : NO_GENERATION;
    }

    /**
     * 解析并校验令牌。
     *
     * @param token JWT 字符串
     * @return 令牌载荷
     * @throws JwtException 令牌非法或已过期
     */
    public Claims parseClaims(String token) {
        return Jwts.parser()
                .verifyWith(secretKey)
                .requireIssuer(properties.getIssuer())
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }

    /**
     * 校验令牌是否有效。
     *
     * @param token JWT 字符串
     * @return true 表示签名正确且未过期
     */
    public boolean validate(String token) {
        try {
            parseClaims(token);
            return true;
        } catch (JwtException | IllegalArgumentException ex) {
            // 令牌非法属于预期内情况（过期、伪造、格式错误），只记 debug，避免刷日志
            log.debug("JWT 校验失败 | reason={}", ex.getMessage());
            return false;
        }
    }

    /**
     * 从令牌中取用户ID。
     *
     * @param token JWT 字符串
     * @return 用户ID
     */
    public Long getUserId(String token) {
        return Long.valueOf(parseClaims(token).getSubject());
    }

    /**
     * 从令牌中取登录名。
     *
     * @param token JWT 字符串
     * @return 登录名
     */
    public String getUsername(String token) {
        return parseClaims(token).get(CLAIM_USERNAME, String.class);
    }

    /**
     * 令牌有效期（秒），用于返回给前端。
     *
     * @return 有效期秒数
     */
    public long getExpireSeconds() {
        return properties.getExpireMinutes() * 60;
    }

    /**
     * 去掉请求头中的令牌前缀。
     *
     * @param headerValue 请求头原始值，如 "Bearer eyJhbGci..."
     * @return 纯令牌；若前缀不匹配则返回 null
     */
    public String resolveToken(String headerValue) {
        if (headerValue == null || headerValue.isBlank()) {
            return null;
        }
        String prefix = properties.getPrefix();
        if (prefix != null && !prefix.isBlank()) {
            if (!headerValue.startsWith(prefix)) {
                return null;
            }
            return headerValue.substring(prefix.length()).trim();
        }
        return headerValue.trim();
    }

    /**
     * 请求头名称。
     *
     * @return 如 Authorization
     */
    public String getHeaderName() {
        return properties.getHeader();
    }
}
