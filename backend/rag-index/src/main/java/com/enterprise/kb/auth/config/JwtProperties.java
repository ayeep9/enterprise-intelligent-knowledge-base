package com.enterprise.kb.auth.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * JWT 相关配置，对应 {@code application.yml} 中的 {@code kb.jwt.*}。
 *
 * <p><b>密钥安全</b>：{@code secret} 支持通过环境变量 {@code KB_JWT_SECRET} 覆盖。
 * 仓库中的默认值仅供本地开发，生产环境必须通过环境变量注入独立密钥，
 * 否则任何拿到源码的人都能伪造令牌。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.jwt")
public class JwtProperties {

    /** 签名密钥，HS256 要求至少 32 字节 */
    private String secret;

    /** 令牌有效期（分钟） */
    private long expireMinutes = 120;

    /** 签发者标识 */
    private String issuer = "enterprise-knowledge-base";

    /** 携带令牌的请求头名称 */
    private String header = "Authorization";

    /** 令牌前缀（含空格） */
    private String prefix = "Bearer ";
}
