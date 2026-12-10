package com.enterprise.kb.common.util;

import java.util.ArrayList;
import java.util.List;

/**
 * 【P4-03】Cron 表达式友好文本渲染工具。
 *
 * <p><b>为什么需要它</b>：前端此前把后端返回的原始 cron 字符串直接渲染进卡片，
 * {@code 0 0 3 * * ?} 这种带空格的串在窄卡片里会被折行拆成几段，看上去像"排版错乱"。
 * 调度侧完全正常（Quartz 自己解析），坏的只是展示层。</p>
 *
 * <p><b>设计约束（重要）</b>：</p>
 * <ul>
 *     <li><b>只做展示</b>：不参与任何调度计算，也不改写存储值；原始 cron 一律原样保留。</li>
 *     <li><b>永不抛异常</b>：非法表达式、字段数不足、空串都返回"原样展示 + 警告"，
 *         展示层不能因为一个 cron 字符串把整张卡片搞成 500。</li>
 *     <li><b>逐字段分行</b>：把 6/7 段表达式拆成"秒/分/时/日/月/周"逐行描述，
 *         窄容器里也不会出现莫名其妙的断行。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
public final class CronFormatUtil {

    /** 无法解析时的提示前缀 */
    public static final String INVALID_PREFIX = "无法解析，按原始值展示：";

    /** 键值分隔符（全角冒号，避免与表达式里的英文符号混排） */
    private static final String SEP = "：";

    /** 通配符 */
    private static final String ANY = "*";

    /** 不指定（Quartz 的 '?'，与 '*' 等价语义） */
    private static final String UNSPECIFIED = "?";

    private CronFormatUtil() {
    }

    /**
     * 把 cron 渲染成多行友好文本。
     *
     * @param cron 原始表达式（可为空）
     * @return 多行文本；非法时返回提示 + 原值
     */
    public static String format(String cron) {
        return String.join("\n", formatLines(cron));
    }

    /**
     * 把 cron 渲染成逐行列表（前端可直接 {@code v-for}）。
     *
     * @param cron 原始表达式（可为空）
     * @return 行列表；非法时只有一行提示
     */
    public static List<String> formatLines(String cron) {
        List<String> lines = new ArrayList<>(8);
        if (cron == null || cron.trim().isEmpty()) {
            lines.add("未配置定时表达式");
            return lines;
        }
        String trimmed = cron.trim();
        String[] parts = trimmed.split("\\s+");
        // Quartz 标准 6 段或 7 段（第 7 段是年）；Spring 的 5 段（缺秒）也接受
        if (parts.length < 5 || parts.length > 7) {
            lines.add(INVALID_PREFIX + trimmed);
            return lines;
        }
        int offset = parts.length == 5 ? -1 : 0;
        String second = offset == 0 ? parts[0] : "0";
        String minute = parts[1 + offset];
        String hour = parts[2 + offset];
        String dayOfMonth = parts[3 + offset];
        String month = parts[4 + offset];
        String dayOfWeek = parts[5 + offset];

        lines.add("秒" + SEP + describeNumber(second, "秒"));
        lines.add("分" + SEP + describeNumber(minute, "分"));
        lines.add("时" + SEP + describeNumber(hour, "时"));
        lines.add("日" + SEP + describeDayOfMonth(dayOfMonth));
        lines.add("月" + SEP + describeMonth(month));
        lines.add("周" + SEP + describeDayOfWeek(dayOfWeek));

        String summary = describeSimpleSchedule(second, minute, hour, dayOfMonth, month, dayOfWeek);
        if (summary != null) {
            lines.add("概览" + SEP + summary);
        }
        return lines;
    }

    /**
     * 简单场景给一句人话概览（每分钟/每小时/每天/每周几），复杂表达式不给概览。
     *
     * @param second     秒
     * @param minute     分
     * @param hour       时
     * @param dayOfMonth 日
     * @param month      月
     * @param dayOfWeek  周
     * @return 概览；无法概括时返回 null
     */
    private static String describeSimpleSchedule(String second, String minute, String hour,
                                                 String dayOfMonth, String month, String dayOfWeek) {
        if (!isAny(month) || !isAnyOrUnspecified(dayOfMonth)) {
            return null;
        }
        boolean everyDay = isAnyOrUnspecified(dayOfWeek);
        if (isAny(second) && isAny(minute) && isAny(hour) && everyDay) {
            return "每分钟执行";
        }
        if (isNumber(second) && isAny(minute) && isAny(hour) && everyDay) {
            return "每分钟第 " + second + " 秒执行";
        }
        if (isNumber(second) && isNumber(minute) && isAny(hour) && everyDay) {
            return "每小时第 " + minute + " 分 " + second + " 秒执行";
        }
        if (isNumber(second) && isNumber(minute) && isNumber(hour)) {
            String time = pad(hour) + ":" + pad(minute) + ":" + pad(second);
            if (everyDay) {
                return "每天 " + time + " 执行";
            }
            String week = describeDayOfWeek(dayOfWeek);
            if (week.startsWith("星期")) {
                return week + " " + time + " 执行";
            }
        }
        return null;
    }

    /**
     * 描述"秒/分/时"这类数值字段（支持 *、*&#47;n、a-b、列表、纯数字）。
     *
     * @param field 字段值
     * @param unit  单位词（秒/分/时）
     * @return 人话描述
     */
    private static String describeNumber(String field, String unit) {
        if (ANY.equals(field)) {
            return "每个" + unit;
        }
        if (field.startsWith("*/")) {
            return "每 " + field.substring(2) + " " + unit;
        }
        if (field.contains("/")) {
            String[] pair = field.split("/", 2);
            return "从 " + pair[0] + " 起，每 " + pair[1] + " " + unit;
        }
        if (field.contains("-")) {
            String[] pair = field.split("-", 2);
            return pair[0] + " 至 " + pair[1] + " " + unit;
        }
        if (field.contains(",")) {
            return "第 " + field.replace(",", "、") + " " + unit;
        }
        if (isNumber(field)) {
            return "第 " + field + " " + unit;
        }
        return field;
    }

    /**
     * 描述"日"字段。
     *
     * @param field 字段值
     * @return 人话描述
     */
    private static String describeDayOfMonth(String field) {
        if (isAnyOrUnspecified(field)) {
            return "每天";
        }
        if (field.startsWith("*/")) {
            return "每 " + field.substring(2) + " 天";
        }
        if (field.contains("/")) {
            String[] pair = field.split("/", 2);
            return "从 " + pair[0] + " 号起，每 " + pair[1] + " 天";
        }
        if (field.contains("-")) {
            return "每月 " + field.replace("-", " 至 ") + " 号";
        }
        if (field.contains(",")) {
            return "每月 " + field.replace(",", "、") + " 号";
        }
        if ("L".equalsIgnoreCase(field)) {
            return "每月最后一天";
        }
        return "每月 " + field + " 号";
    }

    /**
     * 描述"月"字段。
     *
     * @param field 字段值
     * @return 人话描述
     */
    private static String describeMonth(String field) {
        if (ANY.equals(field)) {
            return "每月";
        }
        if (field.startsWith("*/")) {
            return "每 " + field.substring(2) + " 个月";
        }
        if (field.contains("/")) {
            String[] pair = field.split("/", 2);
            return "从 " + pair[0] + " 月起，每 " + pair[1] + " 个月";
        }
        if (field.contains("-")) {
            return field.replace("-", " 至 ") + " 月";
        }
        if (field.contains(",")) {
            return field.replace(",", "、") + " 月";
        }
        return field + " 月";
    }

    /**
     * 描述"周"字段（Quartz：1=SUN … 7=SAT，同时容忍 0=周六与英文缩写）。
     *
     * @param field 字段值
     * @return 人话描述
     */
    private static String describeDayOfWeek(String field) {
        if (isAnyOrUnspecified(field)) {
            return "不限（每天）";
        }
        if ("L".equalsIgnoreCase(field)) {
            return "每周最后一天";
        }
        if (field.length() > 1 && field.endsWith("L")) {
            return weekName(field.substring(0, field.length() - 1)) + "（最后一次）";
        }
        if (field.contains(",")) {
            List<String> names = new ArrayList<>();
            for (String part : field.split(",")) {
                names.add(weekName(part));
            }
            return String.join("、", names);
        }
        if (field.contains("-")) {
            String[] pair = field.split("-", 2);
            return weekName(pair[0]) + " 至 " + weekName(pair[1]);
        }
        return weekName(field);
    }

    /**
     * 数字周转文字。
     *
     * @param raw 原始值
     * @return 星期文本
     */
    private static String weekName(String raw) {
        String value = raw == null ? "" : raw.trim();
        switch (value) {
            case "1":
                return "星期日";
            case "2":
                return "星期一";
            case "3":
                return "星期二";
            case "4":
                return "星期三";
            case "5":
                return "星期四";
            case "6":
                return "星期五";
            case "7":
            case "0":
                return "星期六";
            default:
                return englishWeekName(value);
        }
    }

    /**
     * 英文缩写周（MON/TUE/...）。
     *
     * @param value 原始值
     * @return 星期文本；无法识别时回退为"星期X"
     */
    private static String englishWeekName(String value) {
        String[] codes = {"MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN"};
        String[] names = {"星期一", "星期二", "星期三", "星期四", "星期五", "星期六", "星期日"};
        for (int i = 0; i < codes.length; i++) {
            if (value.regionMatches(true, 0, codes[i], 0, 3)) {
                return names[i];
            }
        }
        return "星期" + value;
    }

    /**
     * 是否纯数字。
     *
     * @param field 字段值
     * @return true 表示全部为数字
     */
    private static boolean isNumber(String field) {
        if (field == null || field.isEmpty()) {
            return false;
        }
        for (int i = 0; i < field.length(); i++) {
            if (!Character.isDigit(field.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * 是否是通配符。
     *
     * @param field 字段值
     * @return true 表示 '*'
     */
    private static boolean isAny(String field) {
        return ANY.equals(field);
    }

    /**
     * 是否是通配符或不指定符。
     *
     * @param field 字段值
     * @return true 表示 '*' 或 '?'
     */
    private static boolean isAnyOrUnspecified(String field) {
        return ANY.equals(field) || UNSPECIFIED.equals(field);
    }

    /**
     * 两位补零。
     *
     * @param value 数字文本
     * @return 补零后的文本
     */
    private static String pad(String value) {
        return value.length() == 1 ? "0" + value : value;
    }
}
