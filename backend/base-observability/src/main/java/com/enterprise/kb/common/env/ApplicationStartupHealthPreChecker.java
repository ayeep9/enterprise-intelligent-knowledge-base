package com.enterprise.kb.common.env;

import com.enterprise.kb.common.error.BizException;
import com.enterprise.kb.common.error.ErrorCode;
import com.enterprise.kb.common.trace.TraceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationPreparedEvent;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.ApplicationListener;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;

import java.util.ArrayList;
import java.util.List;

/**
 * 【E-06】启动前置健康预检入口。
 *
 * <p><b>为什么是 {@link ApplicationPreparedEvent}</b>：这个事件在 {@code refresh()} 之前、
 * Environment 已就绪、业务 Bean 尚未创建时触发——正好是"决定要不要继续启动"的唯一窗口。
 * 如果放到 {@code ApplicationReadyEvent}，数据源/Redis 客户端早就初始化过了，失败只会表现为
 * 一堆 Bean 创建异常，定位成本高得多。</p>
 *
 * <p><b>为什么不用 {@code @Component} 注册</b>：{@code @Component} 监听器要到容器 refresh 完成才被
 * 识别，赶不上 {@code ApplicationPreparedEvent}。因此本类通过
 * {@code META-INF/spring.factories} 的 {@code org.springframework.context.ApplicationListener} 注册，
 * 由 {@code SpringApplication} 在启动早期实例化。</p>
 *
 * <p><b>失败语义</b>：强依赖失败 → 抛 {@link BizException}（{@link ErrorCode#DEPENDENCY_UNAVAILABLE}）
 * 终止启动，日志给出组件名与根因；弱依赖失败 → 按 {@code strategy} 决定是继续（SKIP，仅 WARN + 打点）
 * 还是同样终止（FAIL_FAST）。所有结果写入 {@link StartupHealthReport}，供指标发布与排障使用。</p>
 *
 * @author 企业智能知识库项目组
 */
public class ApplicationStartupHealthPreChecker
        implements ApplicationListener<ApplicationPreparedEvent>, Ordered {

    /** 配置前缀 */
    public static final String PREFIX = "app.env.health-check";

    private static final Logger log = LoggerFactory.getLogger(ApplicationStartupHealthPreChecker.class);

    @Override
    public void onApplicationEvent(ApplicationPreparedEvent event) {
        Environment environment = event.getApplicationContext().getEnvironment();
        EnvironmentHealthCheckProperties properties = bind(environment);
        if (!properties.isEnabled()) {
            StartupHealthReport.recordDisabled(profileOf(environment));
            log.info("{}预检已关闭（{}={}）| profile={} | traceId={}",
                    AbstractHealthChecker.LOG_TAG, PREFIX + ".enabled", false,
                    profileOf(environment), TraceContext.current());
            return;
        }
        // 【E-08】强弱配置就在这里先校验一次：本监听器早于任何 @Component，拿不到校验器 Bean，
        // 只能调静态规则；非法值不会抛异常（回落默认矩阵），这里只负责"让人看见"。
        for (String violation : DependencyStrengthRules.violations(environment)) {
            log.warn("{}强弱配置被忽略，已回落默认矩阵 | {} | profile={} | traceId={}",
                    AbstractHealthChecker.LOG_TAG, violation, profileOf(environment), TraceContext.current());
        }
        List<HealthChecker> checkers = HealthCheckerFactory.create(environment, properties);
        runPreCheck(profileOf(environment), properties, checkers);
    }

    /**
     * 执行预检（抽成公开方法，便于单元测试注入假检查器，不启动整个容器）。
     *
     * @param profile  当前 profile
     * @param props    预检配置
     * @param checkers 检查器列表（按期望顺序）
     * @return 全部结果（按探测顺序）
     * @throws BizException 强依赖失败，或弱依赖失败且策略为 FAIL_FAST
     */
    public List<HealthResult> runPreCheck(String profile,
                                          EnvironmentHealthCheckProperties props,
                                          List<HealthChecker> checkers) {
        List<HealthResult> results = new ArrayList<>();
        String strategy = props.failFast()
                ? EnvironmentHealthCheckProperties.STRATEGY_FAIL_FAST
                : EnvironmentHealthCheckProperties.STRATEGY_SKIP;
        log.info("{}开始环境预检 | profile={} | strategy={} | timeout={}ms | retry={} | components={} | traceId={}",
                AbstractHealthChecker.LOG_TAG, profile, strategy, props.safeConnectTimeoutMs(),
                props.safeRetryCount(), names(checkers), TraceContext.current());
        long start = System.currentTimeMillis();
        for (HealthChecker checker : checkers) {
            int timeout = HealthCheckerFactory.resolveTimeout(props, checker.component());
            HealthResult result = checker.check(timeout);
            results.add(result);
            StartupHealthReport.add(result);
            if (result.up()) {
                continue;
            }
            if (checker.strong()) {
                String failure = "强依赖不可用：" + checker.component();
                StartupHealthReport.fail(profile, strategy, failure);
                log.error("{}环境预检失败，终止启动 | profile={} | component={} | strong=true | cost={}ms | message={} | traceId={}",
                        AbstractHealthChecker.LOG_TAG, profile, checker.component(), result.costMs(),
                        result.message(), TraceContext.current());
                throw new BizException(ErrorCode.DEPENDENCY_UNAVAILABLE,
                        "启动预检失败：强依赖 " + checker.component() + " 不可用（" + result.message() + "）");
            }
            if (props.failFast()) {
                String failure = "弱依赖不可用且策略为 FAIL_FAST：" + checker.component();
                StartupHealthReport.fail(profile, strategy, failure);
                log.error("{}环境预检失败，终止启动 | profile={} | component={} | strong=false | strategy=FAIL_FAST | message={} | traceId={}",
                        AbstractHealthChecker.LOG_TAG, profile, checker.component(), result.message(),
                        TraceContext.current());
                throw new BizException(ErrorCode.DEPENDENCY_UNAVAILABLE,
                        "启动预检失败：弱依赖 " + checker.component() + " 不可用（" + result.message() + "）");
            }
            log.warn("{}弱依赖不可用，按 SKIP 策略继续启动 | profile={} | component={} | message={} | traceId={}",
                    AbstractHealthChecker.LOG_TAG, profile, checker.component(), result.message(),
                    TraceContext.current());
        }
        StartupHealthReport.complete(profile, true, strategy);
        log.info("{}环境预检完成 | profile={} | cost={}ms | results=[{}] | traceId={}",
                AbstractHealthChecker.LOG_TAG, profile, System.currentTimeMillis() - start,
                results.stream().map(HealthResult::shortText).reduce((a, b) -> a + ", " + b).orElse("none"),
                TraceContext.current());
        return results;
    }

    /**
     * 从 Environment 绑定配置（不依赖 @ConfigurationProperties 的 Bean 生命周期）。
     *
     * @param environment 环境
     * @return 配置；绑定失败时返回默认值（默认关闭，等价"不做预检"）
     */
    EnvironmentHealthCheckProperties bind(Environment environment) {
        try {
            return Binder.get(environment)
                    .bind(PREFIX, Bindable.ofInstance(new EnvironmentHealthCheckProperties()))
                    .orElseGet(EnvironmentHealthCheckProperties::new);
        } catch (RuntimeException ex) {
            log.warn("{}预检配置绑定失败，已回落到默认值（关闭） | 原因={} | traceId={}",
                    AbstractHealthChecker.LOG_TAG, ex.getMessage(), TraceContext.current());
            return new EnvironmentHealthCheckProperties();
        }
    }

    /**
     * 当前 profile（多 profile 时逗号连接）。
     *
     * @param environment 环境
     * @return profile 文本
     */
    private String profileOf(Environment environment) {
        String[] active = environment.getActiveProfiles();
        if (active.length == 0) {
            return "default";
        }
        return String.join(",", active);
    }

    /**
     * 组件名列表，用于开始日志。
     *
     * @param checkers 检查器
     * @return 逗号分隔文本
     */
    private String names(List<HealthChecker> checkers) {
        return checkers.stream().map(HealthChecker::component).reduce((a, b) -> a + ", " + b).orElse("none");
    }

    @Override
    public int getOrder() {
        // 必须最早：其它 ApplicationPreparedEvent 监听器可能假定依赖可用
        return Ordered.HIGHEST_PRECEDENCE;
    }
}
