package com.enterprise.kb.migration;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 【P5-05】迁移账本只读查询。
 *
 * <p><b>为什么需要它</b>：P5-04 实测过"迁移失败 → 应用起不来 → 只能去数据库里翻
 * {@code kb_schema_migration}"。运维拿不到 SQL 客户端时，连"哪个版本失败、报的什么错"
 * 都看不到。这里把账本读成 JSON，让排障从"连库猜"变成"看一眼接口"。</p>
 *
 * <p><b>为什么只读</b>：删除迁移记录等于允许"重放迁移"，而重放 {@code ALTER TABLE} /
 * {@code CREATE INDEX} 这类非幂等语句会直接把库里数据搞坏。极端脏数据只允许运维手工清理，
 * 这条边界写进 README 风险清单，不在代码里开写口子。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class SchemaMigrationStatusService {

    /** 单次返回上限：账本只有几十行，封顶是为了防止异常膨胀时接口被拖死。 */
    static final int MAX_ROWS = 500;

    /** 错误栈展示上限：接口是给人看的，2000 字符足够定位第一现场。 */
    static final int ERROR_STACK_DISPLAY_LIMIT = 2000;

    private final JdbcTemplate jdbcTemplate;

    @Autowired
    public SchemaMigrationStatusService(DataSource dataSource) {
        this(new JdbcTemplate(dataSource));
    }

    /**
     * 测试用工厂方法：直接注入 {@link JdbcTemplate}。
     *
     * <p>用静态工厂而不是第二个构造器：Spring 看到两个构造器时无法判断该用哪个，
     * 会直接抛 {@code No default constructor found} 把整个上下文带崩（本轮实测过一次）。</p>
     *
     * @param jdbcTemplate 已配置好的模板
     * @return 服务实例
     */
    static SchemaMigrationStatusService forJdbcTemplate(JdbcTemplate jdbcTemplate) {
        return new SchemaMigrationStatusService(jdbcTemplate);
    }

    private SchemaMigrationStatusService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 查询全部迁移记录（按版本倒序）。
     *
     * @return 记录列表；表不存在时返回空列表而不是抛错
     */
    public List<Map<String, Object>> list() {
        List<Map<String, Object>> rows = new ArrayList<>();
        try {
            List<Map<String, Object>> query = jdbcTemplate.query(
                    "SELECT version, script_name, executed_at, success, note, cost_ms, error_stack FROM "
                            + SchemaMigrationRunner.MIGRATION_TABLE + " ORDER BY version DESC LIMIT " + MAX_ROWS,
                    (rs, rowNum) -> {
                        Map<String, Object> item = view(
                                rs.getInt("version"),
                                rs.getString("script_name"),
                                rs.getTimestamp("executed_at"),
                                rs.getInt("success") == 1,
                                rs.getString("note"),
                                (Long) rs.getObject("cost_ms"),
                                rs.getString("error_stack"));
                        return item;
                    });
            if (query != null) {
                rows = query;
            }
        } catch (RuntimeException ex) {
            // 表不存在（首次启动尚未迁移）/ 列缺失（老库）都按"还没有记录"处理
            log.warn("【P5-05 MIGRATION-LIST】读取迁移账本失败，按空列表返回 | 原因={}", ex.getMessage());
        }
        return rows;
    }

    /**
     * 汇总：总数、成功数、失败数、最后执行时间。
     *
     * @param rows {@link #list()} 的结果
     * @return 汇总视图
     */
    public Map<String, Object> summary(List<Map<String, Object>> rows) {
        int success = 0;
        int failed = 0;
        Object last = null;
        for (Map<String, Object> row : rows) {
            if (Boolean.TRUE.equals(row.get("success"))) {
                success++;
            } else {
                failed++;
            }
            if (last == null && row.get("executedAt") != null) {
                last = row.get("executedAt");
            }
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total", rows.size());
        summary.put("success", success);
        summary.put("failed", failed);
        summary.put("lastExecutedAt", last == null ? "" : last);
        return summary;
    }

    private Map<String, Object> view(int version, String scriptName, Timestamp executedAt, boolean success,
                                     String note, Long costMs, String errorStack) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("version", version);
        item.put("versionTag", SchemaMigrationRunner.versionTag(version));
        item.put("scriptName", scriptName == null ? "" : scriptName);
        item.put("executedAt", executedAt == null ? "" : executedAt.toLocalDateTime().toString());
        item.put("success", success);
        item.put("note", note == null ? "" : note);
        item.put("costMs", costMs == null ? 0L : costMs);
        item.put("errorStack", truncate(errorStack));
        return item;
    }

    private String truncate(String stack) {
        if (stack == null || stack.isEmpty()) {
            return "";
        }
        return stack.length() <= ERROR_STACK_DISPLAY_LIMIT
                ? stack
                : stack.substring(0, ERROR_STACK_DISPLAY_LIMIT) + "...(已截断)";
    }
}
