package com.enterprise.kb.monitor.support;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Map;

/**
 * 【P2-18】统计结果类型归一工具。
 *
 * <p><b>为什么需要它</b>：聚合 SQL 的返回值类型随数据库/驱动而变——</p>
 * <ul>
 *     <li>{@code COUNT(*)} → {@code Long}；</li>
 *     <li>{@code SUM(...)} → {@code BigDecimal}（MySQL 的 DECIMAL 语义）；</li>
 *     <li>{@code AVG(...)} → {@code BigDecimal} 或 {@code Double}；</li>
 *     <li>空集上的聚合 → 整行为 {@code null}（不是 0！例如 {@code SUM} 在没有任何行时返回 NULL）。</li>
 * </ul>
 * <p>若在 Service 里到处写 {@code (Long) map.get(...)}，一次类型不符就是 {@code ClassCastException}
 * 500，而且空集场景几乎必然踩到。因此统一在这里收敛成"永远返回 0 / 0.0 / null"的安全取值。</p>
 *
 * @author 企业智能知识库项目组
 */
public final class MonitorStatSupport {

    /** 比率保留的小数位（看板展示足够，避免浮点噪声影响前端比较） */
    private static final int RATE_SCALE = 4;

    /**
     * 工具类不允许实例化。
     */
    private MonitorStatSupport() {
    }

    /**
     * 取长整型（空值/非数字 → 0）。
     *
     * @param row 聚合结果行（可为 null）
     * @param key 列别名
     * @return 长整型值
     */
    public static long longValue(Map<String, Object> row, String key) {
        Long value = toLong(row == null ? null : row.get(key));
        return value == null ? 0L : value;
    }

    /**
     * 取双精度（空值/非数字 → 0）。
     *
     * @param row 聚合结果行（可为 null）
     * @param key 列别名
     * @return 双精度值
     */
    public static double doubleValue(Map<String, Object> row, String key) {
        Double value = toDouble(row == null ? null : row.get(key));
        return value == null ? 0D : value;
    }

    /**
     * 取时间（空值/无法解析 → null）。
     *
     * @param row 聚合结果行（可为 null）
     * @param key 列别名
     * @return 时间
     */
    public static LocalDateTime dateTime(Map<String, Object> row, String key) {
        Object raw = row == null ? null : row.get(key);
        if (raw == null) {
            return null;
        }
        if (raw instanceof LocalDateTime time) {
            return time;
        }
        if (raw instanceof java.sql.Timestamp timestamp) {
            return timestamp.toLocalDateTime();
        }
        String text = String.valueOf(raw).strip();
        if (text.isEmpty()) {
            return null;
        }
        try {
            return LocalDateTime.parse(text.replace(' ', 'T'));
        } catch (Exception ex) {
            return null;
        }
    }

    /**
     * 计算比率（分母 ≤ 0 时返回 0，避免除零与"N/A 变 NaN"）。
     *
     * @param numerator   分子
     * @param denominator 分母
     * @return 保留 4 位小数的比率
     */
    public static double rate(long numerator, long denominator) {
        if (denominator <= 0L) {
            return 0D;
        }
        double value = (double) numerator / (double) denominator;
        return BigDecimal.valueOf(value)
                .setScale(RATE_SCALE, java.math.RoundingMode.HALF_UP)
                .doubleValue();
    }

    /**
     * 四舍五入为长整型（用于平均耗时这类展示值）。
     *
     * @param value 原始值
     * @return 长整型
     */
    public static long roundToLong(double value) {
        return Math.round(value);
    }

    /**
     * 任意数值转为 Long。
     *
     * @param raw 原始值
     * @return Long；无法转换返回 null
     */
    public static Long toLong(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.valueOf(String.valueOf(raw).strip());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /**
     * 任意数值转为 Double。
     *
     * @param raw 原始值
     * @return Double；无法转换返回 null
     */
    public static Double toDouble(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number number) {
            return number.doubleValue();
        }
        try {
            return Double.valueOf(String.valueOf(raw).strip());
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
