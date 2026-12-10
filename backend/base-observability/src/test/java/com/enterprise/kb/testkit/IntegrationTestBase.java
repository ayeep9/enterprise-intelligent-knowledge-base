package com.enterprise.kb.testkit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.Set;

/**
 * 【E-04】集成测试基类：启动 Spring 上下文，连接 isolated/dev 中间件栈。
 *
 * <p>与 {@link UnitTestBase} 的边界：本类允许真实 Redis / MySQL / Milvus / MinIO / Nacos 交互，
 * 因此对应 {@code @Tag("integration")}，只在 {@code -Pfull-test} 下由 failsafe 执行。</p>
 *
 * <p>提供隔离清理钩子：子类登记本次用例写入的缓存 key 前缀，{@link #cleanupRegisteredKeys()}
 * 在 {@code @AfterEach} 统一删除，避免用例之间互相污染（只删自己登记的，不扫全库）。</p>
 */
@SpringBootTest
@ActiveProfiles("test")
public abstract class IntegrationTestBase {

    protected final Logger log = LoggerFactory.getLogger(getClass());

    private static final String E04_TEST_KEY_PREFIX = "e04:it:";

    /** 子类可置 false 跳过自动清理（例如需要跨用例保留数据）。 */
    protected boolean autoCleanup = true;

    @Autowired(required = false)
    protected StringRedisTemplate redisTemplate;

    @BeforeEach
    void logLayeringHint(TestInfo testInfo) {
        log.info("【E-04】integration 层执行 | class={} | method={}", getClass().getSimpleName(),
                testInfo.getDisplayName());
    }

    @AfterEach
    void cleanupRegisteredKeys() {
        if (!autoCleanup || redisTemplate == null) {
            return;
        }
        try {
            Set<String> keys = redisTemplate.keys(E04_TEST_KEY_PREFIX + "*");
            if (keys != null && !keys.isEmpty()) {
                redisTemplate.delete(keys);
                log.info("【E-04】已清理集成测试缓存 key {} 个", keys.size());
            }
        } catch (RuntimeException ex) {
            // 清理失败不影响用例结论，只告警
            log.warn("【E-04】集成测试缓存清理失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /** 子类写入测试数据时统一用该前缀，确保清理钩子能覆盖。 */
    protected String testKey(String suffix) {
        return E04_TEST_KEY_PREFIX + suffix;
    }
}
