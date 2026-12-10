package com.enterprise.kb.common.env;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.stereotype.Component;

/**
 * 【E-06】把启动预检结果翻译成 Micrometer 指标。
 *
 * <p><b>为什么延后到 {@link ApplicationReadyEvent}</b>：预检发生在 Bean 创建之前，此时
 * {@code MeterRegistry} 还不能用；硬取会提前触发一堆自动配置，甚至把失败场景搞成
 * "打点失败导致启动失败"。所以预检只写 {@link StartupHealthReport}，本类在容器就绪后一次性发布。</p>
 *
 * <p><b>指标口径</b>（任务书指定名称，不改）：</p>
 * <ul>
 *     <li>{@code app.env.health.check.success{component,profile}}：探测成功次数</li>
 *     <li>{@code app.env.health.check.fail{component,profile}}：探测失败次数</li>
 * </ul>
 * <p>预检关闭时不发布任何点（与 P3 系列"关闭零开销"的口径一致）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Component
public class StartupHealthMetricsPublisher implements ApplicationListener<ApplicationReadyEvent> {

    /** 成功计数指标名 */
    public static final String METRIC_SUCCESS = "app.env.health.check.success";

    /** 失败计数指标名 */
    public static final String METRIC_FAIL = "app.env.health.check.fail";

    private static final Logger log = LoggerFactory.getLogger(StartupHealthMetricsPublisher.class);

    private final MeterRegistry meterRegistry;

    /**
     * 构造。
     *
     * @param meterRegistry 指标注册表
     */
    public StartupHealthMetricsPublisher(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    @Override
    public void onApplicationEvent(ApplicationReadyEvent event) {
        publish(StartupHealthReport.current());
    }

    /**
     * 发布一份快照（抽成方法便于单元测试直接断言指标）。
     *
     * @param snapshot 预检快照
     */
    public void publish(StartupHealthReport.Snapshot snapshot) {
        if (snapshot == null || !snapshot.enabled()) {
            return;
        }
        try {
            String profile = snapshot.profile() == null ? "unknown" : snapshot.profile();
            for (HealthResult result : snapshot.results()) {
                record(result.component(), profile, result.up());
            }
            if (snapshot.failure() != null) {
                // 强依赖失败时进程已终止；这里保留"失败也计数"的口径，供被外部捕获/测试场景使用
                record("precheck", profile, false);
            }
        } catch (RuntimeException ex) {
            log.warn("{}预检指标发布失败（忽略） | 原因={}", AbstractHealthChecker.LOG_TAG, ex.getMessage());
        }
    }

    /**
     * 记一个点。
     *
     * @param component 组件名
     * @param profile   profile
     * @param success   是否成功
     */
    private void record(String component, String profile, boolean success) {
        Counter counter = Counter.builder(success ? METRIC_SUCCESS : METRIC_FAIL)
                .description(success ? "启动预检成功次数" : "启动预检失败次数")
                .tag("component", component)
                .tag("profile", profile)
                .register(meterRegistry);
        counter.increment();
    }
}
