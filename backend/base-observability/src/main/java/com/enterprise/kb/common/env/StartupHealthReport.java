package com.enterprise.kb.common.env;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 【E-06】最近一次启动预检的结果快照（进程内静态，供指标发布与排障使用）。
 *
 * <p><b>为什么用静态持有</b>：预检发生在 {@code ApplicationPreparedEvent}，此时 {@code MeterRegistry}
 * 还没就绪；把结果先放进这个快照，等 {@code ApplicationReadyEvent} 再由
 * {@link StartupHealthMetricsPublisher} 一次性翻译成指标。这样既保证"预检失败时启动被终止"
 * 的语义，又不会为了打点而提前初始化 Bean。</p>
 *
 * @author 企业智能知识库项目组
 */
public final class StartupHealthReport {

    private static volatile Snapshot snapshot = Snapshot.empty();

    private StartupHealthReport() {
    }

    /**
     * 记录"预检被关闭"。
     *
     * @param profile 当前 profile
     */
    public static void recordDisabled(String profile) {
        snapshot = new Snapshot(profile, false, "DISABLED", List.of(), System.currentTimeMillis(),
                System.currentTimeMillis(), null);
    }

    /**
     * 记录一条组件结果（边探测边记录，便于失败时也能看到"已经探到哪一步"）。
     *
     * @param result 结果
     */
    public static synchronized void add(HealthResult result) {
        List<HealthResult> merged = new ArrayList<>(snapshot.results());
        merged.add(result);
        snapshot = new Snapshot(snapshot.profile(), snapshot.enabled(), snapshot.strategy(), merged,
                snapshot.startedAt() == 0L ? System.currentTimeMillis() : snapshot.startedAt(),
                System.currentTimeMillis(), snapshot.failure());
    }

    /**
     * 标记预检完成。
     *
     * @param profile  当前 profile
     * @param enabled  是否启用
     * @param strategy 弱依赖策略
     */
    public static synchronized void complete(String profile, boolean enabled, String strategy) {
        snapshot = new Snapshot(profile, enabled, strategy, snapshot.results(), snapshot.startedAt(),
                System.currentTimeMillis(), null);
    }

    /**
     * 标记预检以失败终止。
     *
     * @param profile 当前 profile
     * @param strategy 弱依赖策略
     * @param failure 失败摘要
     */
    public static synchronized void fail(String profile, String strategy, String failure) {
        snapshot = new Snapshot(profile, true, strategy, snapshot.results(), snapshot.startedAt(),
                System.currentTimeMillis(), failure);
    }

    /**
     * 读取当前快照。
     *
     * @return 快照（永不为 null）
     */
    public static Snapshot current() {
        return snapshot;
    }

    /**
     * 清空快照（供单元测试隔离使用）。
     */
    public static void reset() {
        snapshot = Snapshot.empty();
    }

    /**
     * 预检快照。
     *
     * @param profile   当前 profile
     * @param enabled   是否启用预检
     * @param strategy  弱依赖策略
     * @param results   组件结果（探测顺序）
     * @param startedAt 开始时间戳
     * @param finishedAt 结束时间戳
     * @param failure   失败摘要（成功为 null）
     */
    public record Snapshot(String profile, boolean enabled, String strategy, List<HealthResult> results,
                           long startedAt, long finishedAt, String failure) {

        /**
         * 空快照。
         *
         * @return 快照
         */
        public static Snapshot empty() {
            return new Snapshot("unknown", false, "DISABLED", List.of(), 0L, 0L, null);
        }

        /**
         * 耗时。
         *
         * @return 毫秒
         */
        public long costMs() {
            if (startedAt <= 0L || finishedAt <= 0L) {
                return 0L;
            }
            return Math.max(0L, finishedAt - startedAt);
        }

        /**
         * 是否全部可用（未启用预检时视为 true，不阻塞任何判断）。
         *
         * @return true 表示没有 DOWN 结果
         */
        public boolean allUp() {
            return results.stream().allMatch(HealthResult::up);
        }

        /**
         * 运维视图。
         *
         * @return 有序 Map
         */
        public Map<String, Object> view() {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("profile", profile);
            view.put("enabled", enabled);
            view.put("strategy", strategy);
            view.put("costMs", costMs());
            view.put("allUp", allUp());
            view.put("failure", failure);
            List<Map<String, Object>> items = new ArrayList<>();
            for (HealthResult result : results) {
                items.add(result.view());
            }
            view.put("results", Collections.unmodifiableList(items));
            return view;
        }
    }
}
