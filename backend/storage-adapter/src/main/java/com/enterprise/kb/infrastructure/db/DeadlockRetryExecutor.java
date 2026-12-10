package com.enterprise.kb.infrastructure.db;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 数据库死锁的有界重试执行器。
 *
 * <p>解决什么问题：文档解析落库事务（删旧切片 → 批量插新切片 → 改文档状态）
 * 在并发解析同一批文档时会撞上 InnoDB 死锁，异常一路冒到异步解析线程，
 * 最终把文档置为"解析失败"，用户看到的却是英文的
 * {@code Deadlock found when trying to get lock; try restarting transaction}。</p>
 *
 * <p>本类只做两件事，都不改变任何业务语义：</p>
 * <ol>
 *   <li><b>识别死锁</b>：只认死锁（MySQL 错误码 1213 / Spring 的
 *       {@link DeadlockLoserDataAccessException}）。锁等待超时 1205、唯一键冲突、
 *       语法错误等一律<b>不</b>重试——那些重试不但无用，还会把故障放大、延长请求耗时。</li>
 *   <li><b>有界重试 + 死锁图打印</b>：按配置的次数与退避重试；重试耗尽后读取
 *       {@code SHOW ENGINE INNODB STATUS}，把 {@code LATEST DETECTED DEADLOCK}
 *       段落（含表名、索引名、两方持有的锁与等待的锁、被回滚的事务号）写进日志，
 *       让"锁循环"可以被直接定位，而不是靠猜。</li>
 * </ol>
 *
 * <p><b>调用约束（很重要）</b>：重试必须包在事务方法的<b>外面</b>。
 * 若把重试写在事务方法内部，回滚标记（rollback-only）会让后续重试在同一事务里
 * 必然失败，重试等于没做。因此调用方式必须是通过 Spring 代理调用事务方法，
 * 例如 {@code deadlockRetry.execute("解析落库", () -> persistence.xxx(...))}。</p>
 *
 * <p><b>重试为什么是正确解法而不是掩盖问题</b>：InnoDB 死锁检测会主动挑选
 * "代价最小"的事务作为牺牲者回滚，这是数据库的既定行为；牺牲者本就被设计为
 * 由应用重试。真正需要修的是"让死锁不再发生"（例如按知识库串行化解析写入），
 * 那属于结构性优化，与本类的兜底补偿可以叠加，互不冲突。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DeadlockRetryExecutor {

    /** MySQL 死锁错误码：Deadlock found when trying to get lock（可安全重试） */
    private static final int MYSQL_DEADLOCK_ERROR_CODE = 1213;

    /** 驱动/包装层可能丢失错误码时，用原始错误信息兜底识别 */
    private static final String DEADLOCK_MESSAGE_FRAGMENT = "Deadlock found when trying to get lock";

    /** InnoDB 监控输出里死锁段落的起始标记 */
    private static final String DEADLOCK_SECTION_MARKER = "LATEST DETECTED DEADLOCK";

    /** 死锁段落结束于下一条分隔线（每个段落的固定结尾，恰好 12 个连字符） */
    private static final Pattern SECTION_END_PATTERN = Pattern.compile("\\n-{12}\\n");

    /** 异常链最大遍历深度，防御性写法，避免异常自引用导致死循环 */
    private static final int MAX_CAUSE_DEPTH = 10;

    /** 提取"索引 + 库表"，用于把死锁一句话说清楚 */
    private static final Pattern INDEX_OWNER_PATTERN =
            Pattern.compile("index (\\S+) of table `([^`]+)`\\.`([^`]+)`");

    /** 提取被 InnoDB 选中的牺牲事务号 */
    private static final Pattern VICTIM_PATTERN =
            Pattern.compile("\\*\\*\\* WE ROLL BACK TRANSACTION \\((\\d+)\\)");

    /** 统计死锁图里的事务个数 */
    private static final Pattern TRANSACTION_PATTERN =
            Pattern.compile("\\*\\*\\* \\(\\d+\\) TRANSACTION:");

    private final DeadlockRetryProperties properties;

    private final JdbcTemplate jdbcTemplate;

    // ==================================================================
    // 观测埋点（进程内累计计数）
    //
    // 项目没有引入 micrometer/actuator，指标以"结构化日志 + 进程内计数"暴露：
    //   - 每条死锁相关日志都带上累计值，便于 grep 观测趋势；
    //   - metrics() 供单测/运维探针读取快照。
    // ==================================================================

    /** 捕获到的 InnoDB 死锁次数 */
    private final AtomicLong deadlockDetectedCount = new AtomicLong();

    /** 实际发起的重试次数（不含首次尝试） */
    private final AtomicLong retryCount = new AtomicLong();

    /** 重试后成功的次数（死锁补偿生效的直接体现） */
    private final AtomicLong retrySuccessCount = new AtomicLong();

    /** 重试耗尽后放弃的次数（需要人工介入的信号） */
    private final AtomicLong giveUpCount = new AtomicLong();

    /**
     * 重试观测指标快照。
     *
     * @param deadlockDetected 捕获到的 InnoDB 死锁次数
     * @param retries          实际发起的重试次数
     * @param succeeded        重试后成功的次数
     * @param gaveUp           重试耗尽后放弃的次数
     */
    public record RetryMetrics(long deadlockDetected, long retries, long succeeded, long gaveUp) {

        @Override
        public String toString() {
            return "死锁=" + deadlockDetected + " 重试=" + retries
                    + " 重试成功=" + succeeded + " 放弃=" + gaveUp;
        }
    }

    /**
     * 读取累计指标快照（进程级）。
     *
     * @return 指标快照
     */
    public RetryMetrics metrics() {
        return new RetryMetrics(deadlockDetectedCount.get(), retryCount.get(),
                retrySuccessCount.get(), giveUpCount.get());
    }

    /**
     * 执行动作，遇到死锁按配置重试。
     *
     * @param action   动作描述，仅用于日志定位（如"解析落库 documentId=123"）
     * @param supplier 真正要执行的动作，通常是<b>通过代理调用</b>的事务方法
     * @param <T>      返回类型
     * @return 动作返回值
     */
    public <T> T execute(String action, Supplier<T> supplier) {
        int maxAttempts = Math.max(1, properties.getMaxAttempts());
        if (!properties.isEnabled()) {
            return supplier.get();
        }

        RuntimeException lastDeadlock = null;
        int attempt = 0;
        while (attempt < maxAttempts) {
            attempt++;
            try {
                T result = supplier.get();
                if (attempt > 1) {
                    // 重试成功是"死锁补偿生效"的直接证据，必须留痕
                    retrySuccessCount.incrementAndGet();
                    log.info("死锁重试成功 | 操作={} | 第 {}/{} 次尝试成功 | 累计指标={}",
                            action, attempt, maxAttempts, metrics());
                }
                return result;
            } catch (RuntimeException ex) {
                if (!isDeadlock(ex)) {
                    // 非死锁异常立即上抛：只重试死锁是本功能最重要的边界
                    throw ex;
                }
                lastDeadlock = ex;
                deadlockDetectedCount.incrementAndGet();
                if (attempt >= maxAttempts) {
                    giveUpCount.incrementAndGet();
                    log.warn("捕获到 InnoDB 死锁，已达最大尝试次数 {}，不再重试 | 操作={} | 累计指标={} | 原因={}",
                            maxAttempts, action, metrics(), rootCauseMessage(ex));
                    break;
                }
                retryCount.incrementAndGet();
                log.warn("捕获到 InnoDB 死锁，准备重试 | 操作={} | 第 {}/{} 次尝试 | 退避={}ms | 累计指标={} | 原因={}",
                        action, attempt, maxAttempts, delayFor(attempt), metrics(), rootCauseMessage(ex));
                if (!sleep(delayFor(attempt))) {
                    // 线程已被要求中断（如应用停机）：尊重中断，不再重试
                    log.warn("重试等待被中断，停止重试 | 操作={} | 已尝试 {} 次", action, attempt);
                    break;
                }
            }
        }

        reportDeadlockGraph(action, attempt, lastDeadlock);
        throw lastDeadlock;
    }

    /**
     * 判定异常链上是否存在 InnoDB 死锁。
     *
     * <p>刻意<b>不</b>把 {@code CannotAcquireLockException} 直接当作死锁：
     * Spring 会把锁等待超时（1205）翻译成它，而超时重试只会让请求更慢。
     * 只有能确证是 1213 的信号才返回 true。</p>
     *
     * @param ex 异常
     * @return true 表示是死锁，可以安全重试
     */
    public static boolean isDeadlock(Throwable ex) {
        Throwable current = ex;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
            // Spring 对 MySQL 1213 的专用翻译，最可靠的信号
            if (current instanceof DeadlockLoserDataAccessException) {
                return true;
            }
            // 驱动原生异常与任何保留了错误码的包装层（mysql-connector-j 为 runtime 依赖，
            // 故按错误码判定，不直接引用驱动类）
            if (current instanceof SQLException sqlException
                    && sqlException.getErrorCode() == MYSQL_DEADLOCK_ERROR_CODE) {
                return true;
            }
            // 兜底：部分框架包装会丢掉错误码，只剩原始信息
            String message = current.getMessage();
            if (message != null && message.contains(DEADLOCK_MESSAGE_FRAGMENT)) {
                return true;
            }
            Throwable cause = current.getCause();
            current = (cause == current) ? null : cause;
        }
        return false;
    }

    /**
     * 计算第 {@code attempt} 次失败后的退避时长（指数退避，受上限约束）。
     *
     * @param attempt 已失败的尝试序号（从 1 开始）
     * @return 退避毫秒数
     */
    long delayFor(int attempt) {
        long initial = Math.max(0L, properties.getInitialBackoffMs());
        double multiplier = properties.getBackoffMultiplier() <= 0 ? 1.0D : properties.getBackoffMultiplier();
        long max = Math.max(initial, properties.getMaxBackoffMs());
        double delay = initial * Math.pow(multiplier, Math.max(0, attempt - 1));
        if (delay >= max) {
            return max;
        }
        return (long) delay;
    }

    /**
     * 读取并抽取 InnoDB 最近一次死锁的完整锁信息。
     *
     * <p>需要 MySQL {@code PROCESS} 权限。生产环境的业务账号往往没有该权限，
     * 此时这里只记一条带解决建议的告警，<b>绝不</b>因为诊断失败而改变业务结果。</p>
     *
     * @return 死锁段落；读不到时返回 null
     */
    String loadLatestDeadlockSection() {
        String status;
        try {
            status = jdbcTemplate.queryForObject(
                    "SHOW ENGINE INNODB STATUS", (rs, rowNum) -> rs.getString("Status"));
        } catch (DataAccessException ex) {
            log.warn("读取 InnoDB 状态失败，本次无法打印死锁图 | 原因={} | 处理建议："
                            + "为该账号授予 PROCESS 权限，或在 MySQL 上开启 innodb_print_all_deadlocks=ON "
                            + "让死锁图写入数据库错误日志",
                    rootCauseMessage(ex));
            return null;
        }
        String section = extractDeadlockSection(status);
        if (section == null) {
            log.warn("InnoDB 状态中未找到 {} 段落（可能实例刚重启，或死锁发生在其它实例）",
                    DEADLOCK_SECTION_MARKER);
            return null;
        }
        return section;
    }

    /**
     * 从 InnoDB 监控输出中抽取死锁段落。
     *
     * @param innodbStatus {@code SHOW ENGINE INNODB STATUS} 的 Status 列
     * @return 死锁段落；不存在时返回 null
     */
    static String extractDeadlockSection(String innodbStatus) {
        if (innodbStatus == null || innodbStatus.isBlank()) {
            return null;
        }
        int start = innodbStatus.indexOf(DEADLOCK_SECTION_MARKER);
        if (start < 0) {
            return null;
        }
        // 注意：段落标题下面那条下划线是 24 个连字符，不能简单地按"12 个连字符"截断，
        // 否则会把死锁图整段截掉，只剩一个标题。这里要求前后都是换行，精确匹配结束分隔线。
        Matcher end = SECTION_END_PATTERN.matcher(innodbStatus);
        if (end.find(start + DEADLOCK_SECTION_MARKER.length())) {
            return innodbStatus.substring(start, end.start()).stripTrailing();
        }
        return innodbStatus.substring(start).stripTrailing();
    }

    /**
     * 把死锁图压缩成一行摘要，便于日志检索与告警关键字匹配。
     *
     * @param section 死锁段落
     * @return 摘要，如 {@code 表=kb_db.kb_chunk | 索引=uk_chunk_doc_index | 牺牲事务=2 | 事务数=2}
     */
    static String summarize(String section) {
        if (section == null || section.isBlank()) {
            return "无死锁图";
        }
        StringBuilder summary = new StringBuilder();
        Matcher owner = INDEX_OWNER_PATTERN.matcher(section);
        if (owner.find()) {
            summary.append("表=").append(owner.group(2)).append('.').append(owner.group(3))
                    .append(" | 索引=").append(owner.group(1));
        }
        Matcher victim = VICTIM_PATTERN.matcher(section);
        if (victim.find()) {
            summary.append(summary.isEmpty() ? "" : " | ").append("牺牲事务=").append(victim.group(1));
        }
        Matcher transactions = TRANSACTION_PATTERN.matcher(section);
        int count = 0;
        while (transactions.find()) {
            count++;
        }
        if (count > 0) {
            summary.append(summary.isEmpty() ? "" : " | ").append("事务数=").append(count);
        }
        return summary.isEmpty() ? "死锁图格式与预期不符，请查看下方原文" : summary.toString();
    }

    /**
     * 打印死锁图。诊断本身失败不影响业务异常的上抛。
     */
    private void reportDeadlockGraph(String action, int attempts, RuntimeException deadlock) {
        if (deadlock == null || !properties.isReportInnoDbStatus()) {
            return;
        }
        String section = loadLatestDeadlockSection();
        if (section == null) {
            log.error("死锁重试已耗尽且未能取得死锁图 | 操作={} | 尝试次数={} | 请按 traceId 关联数据库错误日志排查",
                    action, attempts);
            return;
        }
        int maxChars = Math.max(200, properties.getReportMaxChars());
        String printable = section.length() > maxChars
                ? section.substring(0, maxChars) + "\n...（已截断，完整内容见 SHOW ENGINE INNODB STATUS）"
                : section;
        log.error("死锁重试已耗尽 | 操作={} | 尝试次数={} | 摘要={}\nInnoDB 死锁图：\n{}",
                action, attempts, summarize(section), printable);
    }

    /**
     * 退避等待。
     *
     * @param millis 等待毫秒数
     * @return true 表示正常等待结束；false 表示线程被中断
     */
    private boolean sleep(long millis) {
        if (millis <= 0) {
            return true;
        }
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * 取异常链最底层的原因信息。
     *
     * @param ex 异常
     * @return 原因描述
     */
    private static String rootCauseMessage(Throwable ex) {
        Throwable cause = ex;
        int depth = 0;
        while (cause.getCause() != null && cause.getCause() != cause && depth++ < MAX_CAUSE_DEPTH) {
            cause = cause.getCause();
        }
        String message = cause.getMessage();
        return (message == null || message.isBlank()) ? cause.getClass().getSimpleName() : message;
    }
}
