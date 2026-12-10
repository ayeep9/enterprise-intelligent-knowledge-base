package com.enterprise.kb.common.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 【P4-03】Cron 展示格式化单元测试。
 *
 * <p>断言口径：只校验"展示层"输出，不涉及 Quartz 调度语义——调度是否准时由 Quartz 自己保证，
 * 本工具一个字节都不参与。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("CronFormatUtil：cron 表达式友好文本渲染")
class CronFormatUtilTest {

    @Test
    @DisplayName("TC-CF01 标准 6 段表达式逐字段分行且带概览")
    void formatsSixFieldCron() {
        List<String> lines = CronFormatUtil.formatLines("0 0 3 * * ?");

        assertThat(lines).hasSize(7);
        assertThat(lines.get(0)).isEqualTo("秒：第 0 秒");
        assertThat(lines.get(1)).isEqualTo("分：第 0 分");
        assertThat(lines.get(2)).isEqualTo("时：第 3 时");
        assertThat(lines.get(3)).isEqualTo("日：每天");
        assertThat(lines.get(4)).isEqualTo("月：每月");
        assertThat(lines.get(5)).isEqualTo("周：不限（每天）");
        assertThat(lines.get(6)).isEqualTo("概览：每天 03:00:00 执行");
    }

    @Test
    @DisplayName("TC-CF02 5 段表达式按缺秒处理（秒补 0）")
    void formatsFiveFieldCron() {
        List<String> lines = CronFormatUtil.formatLines("30 2 * * *");

        assertThat(lines.get(0)).isEqualTo("秒：第 0 秒");
        assertThat(lines.get(1)).isEqualTo("分：第 30 分");
        assertThat(lines.get(2)).isEqualTo("时：第 2 时");
        assertThat(lines.get(6)).isEqualTo("概览：每天 02:30:00 执行");
    }

    @Test
    @DisplayName("TC-CF03 每分钟执行给出一句话概览")
    void formatsEveryMinute() {
        assertThat(CronFormatUtil.formatLines("0 * * * * ?"))
                .last().isEqualTo("概览：每分钟第 0 秒执行");
        assertThat(CronFormatUtil.formatLines("* * * * * ?"))
                .last().isEqualTo("概览：每分钟执行");
    }

    @Test
    @DisplayName("TC-CF04 指定星期几时概览带星期名")
    void formatsWeeklyCron() {
        List<String> lines = CronFormatUtil.formatLines("0 0 4 ? * MON");

        assertThat(lines.get(5)).isEqualTo("周：星期一");
        assertThat(lines).last().isEqualTo("概览：星期一 04:00:00 执行");
    }

    @Test
    @DisplayName("TC-CF05 步长与区间写法")
    void formatsStepAndRange() {
        List<String> lines = CronFormatUtil.formatLines("0 */15 * * * ?");
        assertThat(lines.get(1)).isEqualTo("分：每 15 分");

        List<String> range = CronFormatUtil.formatLines("0 0 1-5 * * ?");
        assertThat(range.get(2)).isEqualTo("时：1 至 5 时");
    }

    @Test
    @DisplayName("TC-CF06 每月最后一天（L）")
    void formatsLastDayOfMonth() {
        List<String> lines = CronFormatUtil.formatLines("0 0 2 L * ?");
        assertThat(lines.get(3)).isEqualTo("日：每月最后一天");
    }

    @Test
    @DisplayName("TC-CF07 非法表达式原样展示 + 提示，不抛异常")
    void invalidCronIsShownRaw() {
        assertThat(CronFormatUtil.format("0 0 3")).isEqualTo(CronFormatUtil.INVALID_PREFIX + "0 0 3");
        assertThat(CronFormatUtil.formatLines("a b c d e f g h")).hasSize(1);
        assertThatCode(() -> CronFormatUtil.format("0 0 3")).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("TC-CF08 空值与空白返回未配置提示")
    void blankCronIsFriendly() {
        assertThat(CronFormatUtil.format(null)).isEqualTo("未配置定时表达式");
        assertThat(CronFormatUtil.format("   ")).isEqualTo("未配置定时表达式");
    }

    @Test
    @DisplayName("TC-CF09 format 与 formatLines 口径一致（换行拼接）")
    void formatJoinsLines() {
        String cron = "0 0 3 * * ?";
        assertThat(CronFormatUtil.format(cron))
                .isEqualTo(String.join("\n", CronFormatUtil.formatLines(cron)));
        assertThat(CronFormatUtil.format(cron)).contains("\n");
    }

    @Test
    @DisplayName("TC-CF10 7 段表达式（带年）也能解析")
    void formatsSevenFieldCron() {
        List<String> lines = CronFormatUtil.formatLines("0 0 3 * * ? 2027");
        assertThat(lines).hasSize(7);
        assertThat(lines.get(0)).isEqualTo("秒：第 0 秒");
        assertThat(lines.get(5)).isEqualTo("周：不限（每天）");
    }
}
