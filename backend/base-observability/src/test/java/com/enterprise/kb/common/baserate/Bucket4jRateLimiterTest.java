package com.enterprise.kb.common.baserate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【E-09】令牌桶测试：突发容量、匀速回填、配置变更重建、缓存淘汰。
 *
 * <p>这组用例守两条容易写错的地方：①桶容量取 {@code burst-capacity} 而不是每秒许可数
 * （两者独立配置）；②阈值被改过之后旧桶必须重建，否则"调小阈值"在过期窗口内不生效。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("E-09 令牌桶限流器")
class Bucket4jRateLimiterTest {

    @Test
    @DisplayName("TC-BL01 突发容量内放行，超出即拒绝并上报剩余令牌")
    void consumesBurstThenRejects() {
        Bucket4jRateLimiter limiter = new Bucket4jRateLimiter();

        Bucket4jRateLimiter.Decision first = limiter.tryAcquire(
                RateLimitGroup.OPERATE, RateLimitDimension.IP, "127.0.0.1", 1, 3);
        Bucket4jRateLimiter.Decision second = limiter.tryAcquire(
                RateLimitGroup.OPERATE, RateLimitDimension.IP, "127.0.0.1", 1, 3);
        Bucket4jRateLimiter.Decision third = limiter.tryAcquire(
                RateLimitGroup.OPERATE, RateLimitDimension.IP, "127.0.0.1", 1, 3);
        Bucket4jRateLimiter.Decision fourth = limiter.tryAcquire(
                RateLimitGroup.OPERATE, RateLimitDimension.IP, "127.0.0.1", 1, 3);

        assertThat(first.allowed()).isTrue();
        assertThat(fourth.allowed()).isFalse();
        assertThat(third.allowed()).isTrue();
        assertThat(second.allowed()).isTrue();
        assertThat(fourth.remaining()).isZero();
        assertThat(fourth.capacity()).isEqualTo(3);
        assertThat(fourth.key()).isEqualTo("OPERATE:IP:127.0.0.1");
    }

    @Test
    @DisplayName("TC-BL02 匀速回填：等待一个补充周期后重新放行")
    void refillsOverTime() throws Exception {
        Bucket4jRateLimiter limiter = new Bucket4jRateLimiter();

        // 每秒 10 个 → 100ms 一个；桶容量 1，故第二个立即被拒
        assertThat(limiter.tryAcquire(RateLimitGroup.BUSINESS, RateLimitDimension.IP, "10.0.0.1", 10, 1)
                .allowed()).isTrue();
        assertThat(limiter.tryAcquire(RateLimitGroup.BUSINESS, RateLimitDimension.IP, "10.0.0.1", 10, 1)
                .allowed()).isFalse();

        Thread.sleep(400L);

        assertThat(limiter.tryAcquire(RateLimitGroup.BUSINESS, RateLimitDimension.IP, "10.0.0.1", 10, 1)
                .allowed()).isTrue();
    }

    @Test
    @DisplayName("TC-BL03 不同维度取值互不影响（IP 隔离 / 用户隔离）")
    void isolatesBucketsByDimensionValue() {
        Bucket4jRateLimiter limiter = new Bucket4jRateLimiter();

        assertThat(limiter.tryAcquire(RateLimitGroup.OPERATE, RateLimitDimension.IP, "1.1.1.1", 1, 1)
                .allowed()).isTrue();
        assertThat(limiter.tryAcquire(RateLimitGroup.OPERATE, RateLimitDimension.IP, "1.1.1.1", 1, 1)
                .allowed()).isFalse();
        // 另一个 IP 有自己的桶
        assertThat(limiter.tryAcquire(RateLimitGroup.OPERATE, RateLimitDimension.IP, "2.2.2.2", 1, 1)
                .allowed()).isTrue();
        // 同一取值但不同维度也是不同桶
        assertThat(limiter.tryAcquire(RateLimitGroup.OPERATE, RateLimitDimension.USER_ID, "1.1.1.1", 1, 1)
                .allowed()).isTrue();
        assertThat(limiter.size()).isGreaterThanOrEqualTo(3L);
    }

    @Test
    @DisplayName("TC-BL04 阈值变更后旧桶重建：改小阈值立即生效")
    void rebuildsBucketWhenLimitsChange() {
        Bucket4jRateLimiter limiter = new Bucket4jRateLimiter();

        // 先给宽松阈值，把桶打满
        limiter.tryAcquire(RateLimitGroup.OPERATE, RateLimitDimension.IP, "10.1.1.1", 100, 100);
        limiter.tryAcquire(RateLimitGroup.OPERATE, RateLimitDimension.IP, "10.1.1.1", 100, 100);

        // 改成 1/1：重建后的桶只有 1 个令牌，因此第一次放行、第二次拒绝
        assertThat(limiter.tryAcquire(RateLimitGroup.OPERATE, RateLimitDimension.IP, "10.1.1.1", 1, 1)
                .allowed()).isTrue();
        assertThat(limiter.tryAcquire(RateLimitGroup.OPERATE, RateLimitDimension.IP, "10.1.1.1", 1, 1)
                .allowed()).isFalse();
    }

    @Test
    @DisplayName("TC-BL05 非法阈值被下限保护，不会构造出零容量桶")
    void clampsIllegalLimits() {
        Bucket4jRateLimiter limiter = new Bucket4jRateLimiter();

        Bucket4jRateLimiter.Decision decision = limiter.tryAcquire(
                RateLimitGroup.OPERATE, RateLimitDimension.IP, "10.2.2.2", 0, 0);

        assertThat(decision.capacity()).isEqualTo(BaseRateLimitProperties.MIN_BURST_CAPACITY);
        assertThat(decision.allowed()).isTrue();
    }

    @Test
    @DisplayName("TC-BL06 key 格式固定为 group:dimension:value")
    void buildsStableKey() {
        assertThat(Bucket4jRateLimiter.buildKey(RateLimitGroup.OPERATE, RateLimitDimension.IP, "127.0.0.1"))
                .isEqualTo("OPERATE:IP:127.0.0.1");
        assertThat(Bucket4jRateLimiter.buildKey(RateLimitGroup.BUSINESS, RateLimitDimension.USER_ID, "10001"))
                .isEqualTo("BUSINESS:USER_ID:10001");
    }

    @Test
    @DisplayName("TC-BL07 空维度取值收敛为 unknown，避免 null key")
    void normalizesBlankDimensionValue() {
        Bucket4jRateLimiter limiter = new Bucket4jRateLimiter();

        assertThat(limiter.tryAcquire(RateLimitGroup.OPERATE, RateLimitDimension.IP, "   ", 5, 2).key())
                .isEqualTo("OPERATE:IP:unknown");
        assertThat(limiter.tryAcquire(RateLimitGroup.OPERATE, RateLimitDimension.IP, null, 5, 2).key())
                .isEqualTo("OPERATE:IP:unknown");
    }

    @Test
    @DisplayName("TC-BL08 缓存容量上限：海量一次性 IP 不会无限增长")
    void evictsWhenCacheIsFull() {
        Bucket4jRateLimiter limiter = new Bucket4jRateLimiter(8L, Duration.ofMinutes(10));

        for (int i = 0; i < 200; i++) {
            limiter.tryAcquire(RateLimitGroup.BUSINESS, RateLimitDimension.IP, "10.9." + i + ".1", 5, 2);
        }

        limiter.cleanUp();

        assertThat(limiter.size()).isLessThanOrEqualTo(8L);
    }

    @Test
    @DisplayName("TC-BL09 clear() 清空所有桶（运维复位 / 测试隔离）")
    void clearRemovesAllBuckets() {
        Bucket4jRateLimiter limiter = new Bucket4jRateLimiter();
        limiter.tryAcquire(RateLimitGroup.OPERATE, RateLimitDimension.IP, "10.3.3.3", 1, 1);
        assertThat(limiter.size()).isPositive();

        limiter.clear();

        assertThat(limiter.size()).isZero();
    }
}
