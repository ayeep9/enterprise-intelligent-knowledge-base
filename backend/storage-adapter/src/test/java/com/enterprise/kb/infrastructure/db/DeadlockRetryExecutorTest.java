package com.enterprise.kb.infrastructure.db;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentMatchers;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 死锁重试执行器单元测试。
 *
 * <p>重点验证三件事：<b>只重试死锁</b>（锁等待超时等一律不重试）、
 * <b>重试次数有界</b>（不会无限重试）、<b>耗尽后能打印死锁图</b>（可定位锁循环）。</p>
 *
 * <p>退避时长在单测里配成 0，避免用例被真实等待拖慢；
 * 退避序列本身用 {@link DeadlockRetryExecutor#delayFor(int)} 做确定性断言，
 * 不用"测时间"这种会抖动的写法。</p>
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class DeadlockRetryExecutorTest {

    /** 与真实 SHOW ENGINE INNODB STATUS 输出同构的样本（含 24 连字符下划线与 12 连字符结束线） */
    private static final String INNODB_STATUS_WITH_DEADLOCK = """
            =====================================
            2026-09-20 20:13:46 0x20e4 INNODB MONITOR OUTPUT
            =====================================
            ------------------------
            LATEST DETECTED DEADLOCK
            ------------------------
            2026-09-20 20:13:46 0x20e4
            *** (1) TRANSACTION:
            TRANSACTION 8712069, ACTIVE 0 sec inserting
            *** (1) HOLDS THE LOCK(S):
            RECORD LOCKS space id 140 page no 5 n bits 72 index uk_chunk_doc_index of table `kb_db`.`kb_chunk` trx id 8712069 lock_mode X
            *** (2) TRANSACTION:
            TRANSACTION 8712068, ACTIVE 0 sec inserting
            *** WE ROLL BACK TRANSACTION (2)
            ------------
            TRANSACTIONS
            ------------
            Trx id counter 8716499
            """;

    private DeadlockRetryProperties properties;

    private JdbcTemplate jdbcTemplate;

    private DeadlockRetryExecutor executor;

    @BeforeEach
    void setUp() {
        properties = new DeadlockRetryProperties();
        properties.setInitialBackoffMs(0L);
        properties.setMaxBackoffMs(0L);
        jdbcTemplate = mock(JdbcTemplate.class);
        executor = new DeadlockRetryExecutor(properties, jdbcTemplate);
    }

    @Test
    @DisplayName("首次即成功：不重试、不查 InnoDB 状态")
    void shouldNotRetryWhenFirstAttemptSucceeds() {
        AtomicInteger attempts = new AtomicInteger();

        String result = executor.execute("单测：首次成功", () -> {
            attempts.incrementAndGet();
            return "ok";
        });

        assertThat(result).isEqualTo("ok");
        assertThat(attempts.get()).isEqualTo(1);
        verify(jdbcTemplate, never()).queryForObject(anyString(), ArgumentMatchers.<RowMapper<String>>any());
    }

    @Test
    @DisplayName("死锁后重试并成功：第 2 次尝试拿到结果")
    void shouldRetryAfterDeadlockAndSucceed() {
        AtomicInteger attempts = new AtomicInteger();

        Integer result = executor.execute("单测：死锁后重试成功", () -> {
            if (attempts.incrementAndGet() == 1) {
                throw deadlock();
            }
            return 7;
        });

        assertThat(result).isEqualTo(7);
        assertThat(attempts.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("非死锁异常不重试：立即上抛且只执行一次")
    void shouldNotRetryNonDeadlockException() {
        AtomicInteger attempts = new AtomicInteger();
        DataAccessResourceFailureException failure = new DataAccessResourceFailureException("连接断开");

        assertThatThrownBy(() -> executor.execute("单测：非死锁异常", () -> {
            attempts.incrementAndGet();
            throw failure;
        })).isSameAs(failure);

        assertThat(attempts.get()).isEqualTo(1);
        verify(jdbcTemplate, never()).queryForObject(anyString(), ArgumentMatchers.<RowMapper<String>>any());
    }

    @Test
    @DisplayName("锁等待超时（1205）不重试：只重试死锁是本功能的核心边界")
    void shouldNotRetryLockWaitTimeout() {
        AtomicInteger attempts = new AtomicInteger();
        CannotAcquireLockException timeout = new CannotAcquireLockException(
                "Lock wait timeout exceeded; try restarting transaction",
                new SQLException("Lock wait timeout exceeded; try restarting transaction", "HY000", 1205));

        assertThatThrownBy(() -> executor.execute("单测：锁等待超时", () -> {
            attempts.incrementAndGet();
            throw timeout;
        })).isSameAs(timeout);

        assertThat(attempts.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("重试次数有界：始终死锁时按配置次数重试后放弃，并抛出原始死锁异常")
    void shouldGiveUpAfterMaxAttempts() {
        properties.setMaxAttempts(3);
        AtomicInteger attempts = new AtomicInteger();
        when(jdbcTemplate.queryForObject(anyString(), ArgumentMatchers.<RowMapper<String>>any()))
                .thenReturn(INNODB_STATUS_WITH_DEADLOCK);

        assertThatThrownBy(() -> executor.execute("单测：重试耗尽", () -> {
            attempts.incrementAndGet();
            throw deadlock();
        })).isInstanceOf(DeadlockLoserDataAccessException.class);

        assertThat(attempts.get()).isEqualTo(3);
        verify(jdbcTemplate).queryForObject(eq("SHOW ENGINE INNODB STATUS"), ArgumentMatchers.<RowMapper<String>>any());
    }

    @Test
    @DisplayName("开关关闭后退化为原始行为：不重试也不再查 InnoDB 状态")
    void shouldNotRetryWhenDisabled() {
        properties.setEnabled(false);
        AtomicInteger attempts = new AtomicInteger();

        assertThatThrownBy(() -> executor.execute("单测：开关关闭", () -> {
            attempts.incrementAndGet();
            throw deadlock();
        })).isInstanceOf(DeadlockLoserDataAccessException.class);

        assertThat(attempts.get()).isEqualTo(1);
        verify(jdbcTemplate, never()).queryForObject(anyString(), ArgumentMatchers.<RowMapper<String>>any());
    }

    @Test
    @DisplayName("退避时长按倍数增长并受上限约束（确定性断言，不依赖计时）")
    void shouldComputeExponentialBackoffWithCap() {
        properties.setInitialBackoffMs(100L);
        properties.setBackoffMultiplier(2.0D);
        properties.setMaxBackoffMs(500L);

        assertThat(executor.delayFor(1)).isEqualTo(100L);
        assertThat(executor.delayFor(2)).isEqualTo(200L);
        assertThat(executor.delayFor(3)).isEqualTo(400L);
        // 400 * 2 = 800 已超过上限 500，必须被压到 500，避免退避把解析线程占死
        assertThat(executor.delayFor(4)).isEqualTo(500L);
        assertThat(executor.delayFor(5)).isEqualTo(500L);
    }

    @Test
    @DisplayName("诊断失败不影响业务：无 PROCESS 权限时仍抛出原始死锁异常")
    void shouldStillThrowOriginalDeadlockWhenDiagnosticsFails() {
        properties.setMaxAttempts(2);
        AtomicInteger attempts = new AtomicInteger();
        when(jdbcTemplate.queryForObject(anyString(), ArgumentMatchers.<RowMapper<String>>any()))
                .thenThrow(new DataAccessResourceFailureException(
                        "Access denied; you need (at least one of) the PROCESS privilege(s) for this operation"));

        assertThatThrownBy(() -> executor.execute("单测：诊断失败", () -> {
            attempts.incrementAndGet();
            throw deadlock();
        })).isInstanceOf(DeadlockLoserDataAccessException.class);

        assertThat(attempts.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("线程被中断时停止重试，并保留中断标志")
    void shouldStopRetryingWhenInterrupted() {
        properties.setInitialBackoffMs(1000L);
        AtomicInteger attempts = new AtomicInteger();

        try {
            assertThatThrownBy(() -> executor.execute("单测：中断", () -> {
                attempts.incrementAndGet();
                // 模拟应用停机：等待期间线程被要求中断
                Thread.currentThread().interrupt();
                throw deadlock();
            })).isInstanceOf(DeadlockLoserDataAccessException.class);

            assertThat(attempts.get()).isEqualTo(1);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            // 清掉中断标志，避免污染后续用例
            Thread.interrupted();
        }
    }

    @ParameterizedTest(name = "{0} → {1}")
    @MethodSource("deadlockSamples")
    @DisplayName("死锁识别：认 1213 / Spring 专用异常 / 原始错误信息，排除 1205 与普通异常")
    void shouldDetectDeadlockPrecisely(String caseName, Throwable ex, boolean expected) {
        assertThat(DeadlockRetryExecutor.isDeadlock(ex)).as(caseName).isEqualTo(expected);
    }

    static Stream<Arguments> deadlockSamples() {
        SQLException deadlockSql = new SQLException(
                "Deadlock found when trying to get lock; try restarting transaction", "40001", 1213);
        SQLException timeoutSql = new SQLException(
                "Lock wait timeout exceeded; try restarting transaction", "HY000", 1205);
        return Stream.of(
                Arguments.of("Spring 对 1213 的专用翻译",
                        new DeadlockLoserDataAccessException("deadlock", deadlockSql), true),
                Arguments.of("驱动原生 1213", deadlockSql, true),
                Arguments.of("包装层包住 1213",
                        new DataAccessResourceFailureException("wrap", deadlockSql), true),
                Arguments.of("错误码丢失、只剩原始信息",
                        new RuntimeException("Deadlock found when trying to get lock; try restarting transaction"), true),
                Arguments.of("嵌套多层的死锁异常",
                        new RuntimeException("外层", new IllegalStateException("中层",
                                new DeadlockLoserDataAccessException("deadlock", deadlockSql))), true),
                Arguments.of("锁等待超时 1205", timeoutSql, false),
                Arguments.of("Spring 翻译的锁等待超时",
                        new CannotAcquireLockException("Lock wait timeout exceeded", timeoutSql), false),
                Arguments.of("普通运行时异常", new RuntimeException("空指针"), false),
                Arguments.of("异常为 null", null, false));
    }

    @Test
    @DisplayName("死锁图抽取：跳过 24 连字符下划线，截到 12 连字符结束分隔线")
    void shouldExtractDeadlockSectionWithoutCuttingTheGraph() {
        String section = DeadlockRetryExecutor.extractDeadlockSection(INNODB_STATUS_WITH_DEADLOCK);

        assertThat(section)
                .isNotNull()
                .startsWith("LATEST DETECTED DEADLOCK")
                .contains("*** (1) TRANSACTION:")
                .contains("uk_chunk_doc_index")
                .contains("*** WE ROLL BACK TRANSACTION (2)")
                .doesNotContain("TRANSACTIONS")
                .doesNotContain("Trx id counter");
    }

    @Test
    @DisplayName("死锁图抽取：没有死锁段落时返回 null，不抛异常")
    void shouldReturnNullWhenNoDeadlockSection() {
        assertThat(DeadlockRetryExecutor.extractDeadlockSection(null)).isNull();
        assertThat(DeadlockRetryExecutor.extractDeadlockSection("   ")).isNull();
        assertThat(DeadlockRetryExecutor.extractDeadlockSection("INNODB MONITOR OUTPUT\n无死锁")).isNull();
    }

    @Test
    @DisplayName("死锁摘要：一句话给出库表、索引、牺牲事务与事务数")
    void shouldSummarizeDeadlockGraph() {
        String summary = DeadlockRetryExecutor.summarize(
                DeadlockRetryExecutor.extractDeadlockSection(INNODB_STATUS_WITH_DEADLOCK));

        assertThat(summary)
                .contains("表=kb_db.kb_chunk")
                .contains("索引=uk_chunk_doc_index")
                .contains("牺牲事务=2")
                .contains("事务数=2");
    }

    /** 构造一个与真实链路等价的死锁异常（Spring 对 MySQL 1213 的翻译） */
    private static DeadlockLoserDataAccessException deadlock() {
        return new DeadlockLoserDataAccessException("Deadlock found when trying to get lock; try restarting transaction",
                new SQLException("Deadlock found when trying to get lock; try restarting transaction", "40001", 1213));
    }

    @Test
    @DisplayName("配置绑定：application.yml 里的 kb.db.deadlock-retry.* 键能真正绑定到配置类")
    void shouldBindKebabCaseConfigurationKeys() {
        // 键名写错时 Spring 默认静默忽略，调参会"看起来配了但没生效"，所以这里显式验证绑定
        new ApplicationContextRunner()
                .withUserConfiguration(PropertiesBindingConfig.class)
                .withPropertyValues(
                        "kb.db.deadlock-retry.enabled=false",
                        "kb.db.deadlock-retry.max-attempts=7",
                        "kb.db.deadlock-retry.initial-backoff-ms=50",
                        "kb.db.deadlock-retry.backoff-multiplier=3.0",
                        "kb.db.deadlock-retry.max-backoff-ms=800",
                        "kb.db.deadlock-retry.report-inno-db-status=false",
                        "kb.db.deadlock-retry.report-max-chars=1234")
                .run(context -> {
                    DeadlockRetryProperties bound = context.getBean(DeadlockRetryProperties.class);
                    assertThat(bound.isEnabled()).isFalse();
                    assertThat(bound.getMaxAttempts()).isEqualTo(7);
                    assertThat(bound.getInitialBackoffMs()).isEqualTo(50L);
                    assertThat(bound.getBackoffMultiplier()).isEqualTo(3.0D);
                    assertThat(bound.getMaxBackoffMs()).isEqualTo(800L);
                    assertThat(bound.isReportInnoDbStatus()).isFalse();
                    assertThat(bound.getReportMaxChars()).isEqualTo(1234);
                });
    }

    /** 仅用于配置绑定验证的极简上下文 */
    @Configuration
    @EnableConfigurationProperties(DeadlockRetryProperties.class)
    static class PropertiesBindingConfig {
    }
}
