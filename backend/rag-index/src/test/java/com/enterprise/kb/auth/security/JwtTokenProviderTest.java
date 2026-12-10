package com.enterprise.kb.auth.security;

import com.enterprise.kb.auth.config.JwtProperties;
import io.jsonwebtoken.Claims;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * JWT 令牌提供者单元测试（纯逻辑，不启动 Spring 容器、不连数据库）。
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class JwtTokenProviderTest {

    private static final String SECRET = "unit-test-secret-must-be-at-least-32-bytes-long";

    private JwtProperties properties;
    private JwtTokenProvider provider;

    @BeforeEach
    void setUp() {
        properties = new JwtProperties();
        properties.setSecret(SECRET);
        properties.setExpireMinutes(60);
        properties.setIssuer("enterprise-knowledge-base");
        properties.setHeader("Authorization");
        properties.setPrefix("Bearer ");
        provider = new JwtTokenProvider(properties);
    }

    @Test
    @DisplayName("生成的令牌应能被正确解析出用户ID与登录名")
    void shouldGenerateAndParseToken() {
        String token = provider.generateToken(1001L, "admin");

        assertThat(token).isNotBlank();
        assertThat(provider.validate(token)).isTrue();
        assertThat(provider.getUserId(token)).isEqualTo(1001L);
        assertThat(provider.getUsername(token)).isEqualTo("admin");

        Claims claims = provider.parseClaims(token);
        assertThat(claims.getIssuer()).isEqualTo("enterprise-knowledge-base");
        assertThat(claims.getExpiration()).isAfter(claims.getIssuedAt());
    }

    @Test
    @DisplayName("令牌被篡改后校验必须失败")
    void shouldRejectTamperedToken() {
        String token = provider.generateToken(1L, "admin");

        // 尾部追加字符会破坏签名
        assertThat(provider.validate(token + "x")).isFalse();
        // 替换 payload 段的字符同样会破坏签名
        String tampered = token.substring(0, token.lastIndexOf('.')) + ".AAAA";
        assertThat(provider.validate(tampered)).isFalse();
    }

    @Test
    @DisplayName("过期令牌校验必须失败")
    void shouldRejectExpiredToken() {
        properties.setExpireMinutes(-1);
        String expiredToken = provider.generateToken(1L, "admin");

        assertThat(provider.validate(expiredToken)).isFalse();
    }

    @Test
    @DisplayName("完全非法的字符串不应抛异常，而是返回校验失败")
    void shouldRejectMalformedToken() {
        assertThat(provider.validate("not-a-jwt-token")).isFalse();
        assertThat(provider.validate("")).isFalse();
    }

    @Test
    @DisplayName("密钥不足 32 字节时应在构造阶段就失败")
    void shouldFailFastWhenSecretTooShort() {
        JwtProperties weak = new JwtProperties();
        weak.setSecret("too-short");

        assertThatThrownBy(() -> new JwtTokenProvider(weak))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("kb.jwt.secret");
    }

    @Test
    @DisplayName("resolveToken 应正确剥离 Bearer 前缀并拒绝错误前缀")
    void shouldResolveTokenWithPrefix() {
        assertThat(provider.resolveToken("Bearer abc.def.ghi")).isEqualTo("abc.def.ghi");
        assertThat(provider.resolveToken("Basic abc")).isNull();
        assertThat(provider.resolveToken(null)).isNull();
        assertThat(provider.resolveToken("   ")).isNull();
    }
}
