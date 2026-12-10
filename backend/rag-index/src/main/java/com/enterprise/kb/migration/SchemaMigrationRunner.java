package com.enterprise.kb.migration;

import com.enterprise.kb.common.metrics.MetricsRegistry;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.util.StreamUtils;

/**
 * 版本化幂等数据库迁移执行器（E-05）。
 *
 * <p><b>为什么需要它</b>：docker 编排里的 MySQL 初始化目录只在"数据卷为空"时执行一次，
 * 之后的增量脚本（新建表 / 新增字段 / 新增权限）在存量卷上永远不会自动补齐，于是出现
 * schema 漂移：旧卷缺表缺列，定时任务一跑就报 {@code Unknown column / Table doesn't exist}。</p>
 *
 * <p><b>幂等策略</b>（三重保证）：
 * <ol>
 *   <li>版本表 {@code kb_schema_migration} 记录已执行版本，已记录的直接跳过；</li>
 *   <li>同一版本执行失败时记录 {@code success=0} 并阻断启动，绝不静默跳过；</li>
 *   <li>存量库基线接管：迁移表为空但业务表已存在（老卷 / 首启由 MySQL 初始化目录建过表）
 *       时，把现有脚本登记为已执行，避免重复执行 ALTER 造成 {@code Duplicate column}。</li>
 * </ol>
 *
 * <p><b>启动时机</b>：实现 {@link SmartLifecycle}，phase 取 {@code Integer.MIN_VALUE + 100}，
 * 早于 {@code @Scheduled} 定时器与其他生命周期 Bean 启动，避免定时任务先于建表执行。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SchemaMigrationRunner implements SmartLifecycle {

    /** 版本表名。 */
    static final String MIGRATION_TABLE = "kb_schema_migration";

    /** 判断"业务表是否已存在"的探针表。 */
    static final String PROBE_TABLE = "sys_user";

    /** 日志前缀，便于 grep。 */
    static final String LOG_TAG = "【E-05 SCHEMA-MIGRATION】";

    /** 【P5-05】迁移结果计数（导出名 {@code app_schema_migration_result_total}）。 */
    static final String METRIC_RESULT = "app.schema.migration.result";

    /** 【P5-05】单个版本迁移耗时（导出名 {@code app_schema_migration_duration_seconds}）。 */
    static final String METRIC_DURATION = "app.schema.migration.duration";

    /** 错误栈落库上限：够定位即可，避免把整个栈写进一行 VARCHAR/TEXT 撑爆。 */
    static final int ERROR_STACK_LIMIT = 4000;

    private static final Pattern VERSION_PATTERN = Pattern.compile("^(\\d+)[-_].*\\.sql$");

    /**
     * JVM 内迁移锁。
     *
     * <p>进程内只允许一个线程真正执行迁移：多实例/多上下文同时启动时，第二个线程等在锁上，
     * 拿到锁后重读版本表即可发现"succeeded 已记录"并跳过。跨实例的并发仍由数据库主键与
     * 事务语义兜底（本类不引入分布式锁，见 README 风险边界）。</p>
     */
    private static final ReentrantLock MIGRATION_LOCK = new ReentrantLock();

    private final DataSource dataSource;
    private final SchemaMigrationProperties properties;

    private volatile boolean running;

    @Override
    public void start() {
        if (!properties.isEnabled()) {
            log.info("{}未启用（app.migration.enabled=false），跳过版本化迁移", LOG_TAG);
            running = true;
            return;
        }
        try {
            migrate();
        } catch (RuntimeException ex) {
            if (properties.isFailOnError()) {
                throw ex;
            }
            log.error("{}迁移失败但配置为不阻断启动：{}", LOG_TAG, ex.getMessage(), ex);
        }
        running = true;
    }

    @Override
    public void stop() {
        running = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return Integer.MIN_VALUE + 100;
    }

    @Override
    public boolean isAutoStartup() {
        return true;
    }

    /**
     * 执行迁移主流程（对包可见，便于单元测试直接调用）。
     */
    void migrate() {
        migrate(new JdbcTemplate(dataSource));
    }

    /**
     * 迁移主体，注入 JdbcTemplate 便于单元测试直接验证幂等分支。
     *
     * <p>【P5-05】外层加 JVM 内锁：同进程并发启动时只有第一个线程真正跑迁移，
     * 其余线程进入后发现版本已记录即跳过。</p>
     *
     * @param jdbc JDBC 模板
     */
    void migrate(JdbcTemplate jdbc) {
        if (!properties.isEnabled()) {
            return;
        }
        boolean locked = MIGRATION_LOCK.tryLock();
        if (!locked) {
            log.info("{}已有线程正在执行迁移，本次等待其完成", LOG_TAG);
        }
        try {
            if (!locked) {
                MIGRATION_LOCK.lock();
            }
            doMigrate(jdbc);
        } finally {
            MIGRATION_LOCK.unlock();
        }
    }

    private void doMigrate(JdbcTemplate jdbc) {
        jdbc.execute("CREATE TABLE IF NOT EXISTS " + MIGRATION_TABLE + " ("
                + "version INT NOT NULL PRIMARY KEY, "
                + "script_name VARCHAR(200) NOT NULL, "
                + "executed_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP, "
                + "success TINYINT NOT NULL DEFAULT 1, "
                + "note VARCHAR(500) NULL"
                + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='E-05 版本化迁移记录'");
        ensureLedgerColumns(jdbc);

        List<MigrationScript> scripts = loadScripts();
        if (scripts.isEmpty()) {
            log.info("{}未找到任何迁移脚本（locations={}）", LOG_TAG, properties.getLocations());
            return;
        }
        List<Integer> applied = jdbc.queryForList(
                "SELECT version FROM " + MIGRATION_TABLE + " WHERE success = 1", Integer.class);
        if (applied.isEmpty() && properties.isAdoptExistingBaseline() && tableExists(jdbc, PROBE_TABLE)) {
            adoptBaseline(jdbc, scripts);
            return;
        }
        int executed = 0;
        for (MigrationScript script : scripts) {
            if (applied.contains(script.version())) {
                continue;
            }
            clearFailedRow(jdbc, script);
            executeScript(jdbc, script);
            executed++;
        }
        log.info("{}迁移完成 | 脚本总数={} | 本次执行={} | 已跳过={}",
                LOG_TAG, scripts.size(), executed, scripts.size() - executed);
    }

    /**
     * 【P5-05】执行前清理同版本的失败记录。
     *
     * <p>为什么必须删而不是 upsert：{@code version} 是主键，上一轮失败留下的 {@code success=0}
     * 行会让本轮 {@code INSERT} 直接撞主键（P5-04 实测：{@code Duplicate entry '39'} 阻断启动，
     * 只能人工连库删行）。先删同版本失败行，重试就从"需要人肉介入"变成"重启即可"。</p>
     */
    private void clearFailedRow(JdbcTemplate jdbc, MigrationScript script) {
        try {
            int removed = jdbc.update(
                    "DELETE FROM " + MIGRATION_TABLE + " WHERE version = ? AND success = 0", script.version());
            if (removed > 0) {
                log.warn("{}【迁移重试】清理上次失败记录后重新执行 | 版本={} | 删除行数={}",
                        LOG_TAG, versionTag(script.version()), removed);
            }
        } catch (RuntimeException ex) {
            log.warn("{}清理失败记录时出错（忽略，后续 INSERT 可能撞主键）：{}", LOG_TAG, ex.getMessage());
        }
    }

    /**
     * 【P5-05】确保迁移记录表具备 {@code cost_ms} / {@code error_stack} 列。
     *
     * <p>为什么不写成 {@code db/NN-*.sql}：这张表由迁移器自己拥有，且必须在"迁移器能记录
     * 任何一条迁移"之前就绪；用脚本迁移它会出现"要先跑迁移才能记录迁移"的循环依赖。
     * 建列走 information_schema 判断 + ALTER，重复启动天然幂等。</p>
     */
    private void ensureLedgerColumns(JdbcTemplate jdbc) {
        ensureColumn(jdbc, "cost_ms", "BIGINT NULL");
        ensureColumn(jdbc, "error_stack", "TEXT NULL");
    }

    private void ensureColumn(JdbcTemplate jdbc, String column, String ddl) {
        try {
            Integer count = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.COLUMNS"
                            + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = ?",
                    Integer.class, MIGRATION_TABLE, column);
            if (count != null && count > 0) {
                return;
            }
            jdbc.execute("ALTER TABLE " + MIGRATION_TABLE + " ADD COLUMN " + column + " " + ddl);
            log.info("{}迁移记录表补列 | {}.{}", LOG_TAG, MIGRATION_TABLE, column);
        } catch (RuntimeException ex) {
            log.warn("{}检查/补充列 {} 失败（忽略）：{}", LOG_TAG, column, ex.getMessage());
        }
    }

    private void adoptBaseline(JdbcTemplate jdbc, List<MigrationScript> scripts) {
        for (MigrationScript script : scripts) {
            jdbc.update("INSERT IGNORE INTO " + MIGRATION_TABLE
                    + " (version, script_name, success, note) VALUES (?, ?, 1, ?)",
                    script.version(), script.name(), "baseline-adopt");
        }
        log.warn("{}检测到存量库（{} 已存在）且迁移表为空，已接管基线并登记 {} 个脚本为已执行；"
                        + "如需重放请手工清空 {} 后重启",
                LOG_TAG, PROBE_TABLE, scripts.size(), MIGRATION_TABLE);
    }

    private void executeScript(JdbcTemplate jdbc, MigrationScript script) {
        List<String> statements = SqlScriptSplitter.split(script.content());
        log.info("{}【迁移开始】{} {}（{} 条语句）",
                LOG_TAG, versionTag(script.version()), script.name(), statements.size());
        long start = System.currentTimeMillis();
        try {
            for (String sql : statements) {
                jdbc.execute(sql);
            }
            long costMs = System.currentTimeMillis() - start;
            jdbc.update("INSERT INTO " + MIGRATION_TABLE
                            + " (version, script_name, success, note, cost_ms) VALUES (?, ?, 1, ?, ?)"
                            + " ON DUPLICATE KEY UPDATE script_name = VALUES(script_name), success = 1,"
                            + " note = VALUES(note), cost_ms = VALUES(cost_ms), error_stack = NULL",
                    script.version(), script.name(), "cost=" + costMs + "ms", costMs);
            recordResult(script.version(), true, costMs);
            log.info("{}【迁移成功】{}", LOG_TAG, successMessage(script.version(), costMs));
        } catch (RuntimeException ex) {
            markFailed(jdbc, script, ex, System.currentTimeMillis() - start);
            throw new IllegalStateException(
                    "数据库迁移中断于 V" + String.format("%04d", script.version()) + " " + script.name()
                            + "：" + ex.getMessage(), ex);
        }
    }

    private void markFailed(JdbcTemplate jdbc, MigrationScript script, RuntimeException ex, long costMs) {
        try {
            jdbc.update("INSERT INTO " + MIGRATION_TABLE
                            + " (version, script_name, success, note, cost_ms, error_stack)"
                            + " VALUES (?, ?, 0, ?, ?, ?)"
                            + " ON DUPLICATE KEY UPDATE success = 0, note = VALUES(note),"
                            + " cost_ms = VALUES(cost_ms), error_stack = VALUES(error_stack)",
                    script.version(), script.name(), trim(ex.getMessage()), costMs, stackOf(ex));
        } catch (RuntimeException ignore) {
            log.warn("{}记录失败版本时出错（忽略）：{}", LOG_TAG, ignore.getMessage());
        }
        recordResult(script.version(), false, costMs);
        log.error("{}【迁移失败】{} {} | 耗时={}ms | 原因={} | 下次启动会自动清理本记录并重试",
                LOG_TAG, versionTag(script.version()), script.name(), costMs, ex.getMessage(), ex);
    }

    /**
     * 上报迁移结果指标（失败只 WARN，绝不因埋点把迁移带崩）。
     *
     * @param version 版本号
     * @param success 是否成功
     * @param costMs  耗时（毫秒）
     */
    private void recordResult(int version, boolean success, long costMs) {
        String tag = versionTag(version);
        try {
            MetricsRegistry.increment(METRIC_RESULT, "version", tag, "success", String.valueOf(success));
            MetricsRegistry.recordDuration(METRIC_DURATION, costMs * 1_000_000L, "version", tag);
        } catch (RuntimeException ex) {
            log.warn("{}迁移指标上报失败（忽略）：{}", LOG_TAG, ex.getMessage());
        }
    }

    /**
     * 把异常栈压成一行文本（截断到 {@link #ERROR_STACK_LIMIT}）。
     *
     * @param ex 异常
     * @return 栈文本，null 异常返回 null
     */
    static String stackOf(Throwable ex) {
        if (ex == null) {
            return null;
        }
        StringWriter writer = new StringWriter();
        ex.printStackTrace(new PrintWriter(writer));
        String stack = writer.toString();
        return stack.length() <= ERROR_STACK_LIMIT ? stack : stack.substring(0, ERROR_STACK_LIMIT);
    }

    private List<MigrationScript> loadScripts() {
        List<MigrationScript> scripts = new ArrayList<>();
        try {
            Resource[] resources = new PathMatchingResourcePatternResolver()
                    .getResources(properties.getLocations());
            for (Resource resource : resources) {
                String name = resource.getFilename();
                if (name == null) {
                    continue;
                }
                Matcher matcher = VERSION_PATTERN.matcher(name);
                if (!matcher.matches()) {
                    log.debug("{}跳过非版本化脚本：{}", LOG_TAG, name);
                    continue;
                }
                scripts.add(new MigrationScript(Integer.parseInt(matcher.group(1)), name,
                        StreamUtils.copyToString(resource.getInputStream(), StandardCharsets.UTF_8)));
            }
        } catch (Exception ex) {
            throw new IllegalStateException("加载迁移脚本失败：" + ex.getMessage(), ex);
        }
        scripts.sort(Comparator.comparingInt(MigrationScript::version));
        return scripts;
    }

    private boolean tableExists(JdbcTemplate jdbc, String table) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?",
                Integer.class, table);
        return count != null && count > 0;
    }

    /**
     * 版本号展示格式（V0001 风格）。
     *
     * @param version 版本号
     * @return 形如 {@code V0033} 的标签
     */
    static String versionTag(int version) {
        return String.format("V%04d", version);
    }

    /**
     * 【P4-05】单条脚本执行成功的日志正文。
     *
     * <p><b>为什么单独抽方法</b>：P4-04 实测这里打出了 {@code VV0036}——{@code versionTag}
     * 自带 {@code V} 前缀，日志模板又追加了一个 {@code V}。把"正文"抽成纯函数后，
     * 双 V 这类问题可以被单测直接钉住，而不是靠人眼看日志。</p>
     *
     * @param version 版本号
     * @param costMs  执行耗时（毫秒）
     * @return 形如 {@code V0036 执行成功 | 耗时=53ms} 的正文（版本标识只出现一次）
     */
    static String successMessage(int version, long costMs) {
        return versionTag(version) + " 执行成功 | 耗时=" + costMs + "ms";
    }

    private String trim(String text) {
        if (text == null) {
            return null;
        }
        return text.length() <= 500 ? text : text.substring(0, 500);
    }

    /**
     * 一条迁移脚本。
     *
     * @param version 版本号（文件名数字前缀）
     * @param name    文件名
     * @param content 脚本内容
     */
    record MigrationScript(int version, String name, String content) {
    }
}
