package com.enterprise.kb.common.doc;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.cloud.context.config.annotation.RefreshScope;

/**
 * 【E-03】接口文档开关。
 *
 * <p>放在 Nacos 上（{@code kb.rag.doc.*}），支持热刷新：</p>
 * <ul>
 *     <li>{@code enabled=false} 时 {@code /v3/api-docs/**} 与 UI 直接返回 404，不泄露任何接口清单；</li>
 *     <li>{@code require-auth=true}（默认）时未登录访问文档返回 401，与业务接口鉴权保持一致；</li>
 *     <li>本地联调可临时把 {@code require-auth} 置 false，生产建议两项都关闭。</li>
 * </ul>
 *
 * <p>刻意不加 {@code @Component} 与类级 {@code @Validated}：与 P3 系列配置类保持同一约定，
 * 由 {@code @EnableConfigurationProperties} 显式注册，避免双重代理导致默认值丢失。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@RefreshScope
@ConfigurationProperties(DocProperties.PREFIX)
public class DocProperties {

    /** 配置前缀 */
    public static final String PREFIX = "kb.rag.doc";

    /** 是否启用接口文档，默认开启（开发环境）；生产建议 false */
    private boolean enabled = true;

    /** 文档是否要求登录，默认 true；false 表示开发白名单放开 */
    private boolean requireAuth = true;
}
