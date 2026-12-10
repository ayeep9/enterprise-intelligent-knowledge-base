package com.enterprise.kb.rag.redis;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 【P3-23】Redis 全局超时装配。
 *
 * <p>用带超时的 {@link StringRedisTemplate} 子类替换 Boot 自动装配的模板，
 * 使**全项目 30 个 Redis Store**（会话、限流、解析队列、计数、埋点、配置等）
 * 无需改一行代码即获得统一的超时保护。</p>
 *
 * <p>为什么能替换：Boot 的 {@code stringRedisTemplate} 是
 * {@code @ConditionalOnMissingBean}，用户配置优先装配，因此这里定义同名 Bean 即可接管。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Configuration
public class RagRedisTimeoutConfiguration {

    /**
     * 全局 Redis 模板（带超时包装）。
     *
     * @param connectionFactory Redis 连接工厂
     * @param wrapper           超时包装器
     * @return 模板
     */
    @Bean
    @Primary
    public StringRedisTemplate stringRedisTemplate(RedisConnectionFactory connectionFactory,
                                                   RagRedisTimeoutWrapper wrapper) {
        StringRedisTemplate template = new RagRedisTimeoutStringRedisTemplate(connectionFactory, wrapper);
        log.info("【P3-23】Redis 全局超时模板已装配 | 实现={} | 说明=所有 StringRedisTemplate 注入点自动获得超时保护",
                template.getClass().getSimpleName());
        return template;
    }
}
