package com.enterprise.kb.common.trace;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * 【E-02】调度器配置：给所有 {@code @Scheduled} 任务补 traceId。
 *
 * <p><b>为什么声明 TaskScheduler Bean</b>：项目此前用 Spring Boot 默认调度器
 * （单线程 {@code ThreadPoolTaskScheduler}，池大小 1，线程名前缀 {@code scheduling-}）。
 * 默认调度器没有装饰点可用，因此这里声明一个**同参数**的调度器替换它，
 * 外面套一层 {@link TraceTaskScheduler} 注入 traceId——池大小仍是 1，
 * 线程名前缀改成 {@code sched-} 以便日志一眼识别，不改变任何任务的 cron/fixedDelay。</p>
 *
 * <p>存在本 Bean 后，{@code TaskSchedulingAutoConfiguration} 会退让（{@code @ConditionalOnMissingBean}），
 * 不会产生第二个调度线程池。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Configuration
public class TraceSchedulingConfig {

    /** 与 Spring Boot 默认调度器保持一致的池大小，不放大也不缩小 */
    private static final int SCHEDULER_POOL_SIZE = 1;

    /**
     * 带 traceId 的调度器。
     *
     * @return 调度器
     */
    @Bean
    public TaskScheduler taskScheduler() {
        ThreadPoolTaskScheduler delegate = new ThreadPoolTaskScheduler();
        delegate.setPoolSize(SCHEDULER_POOL_SIZE);
        delegate.setThreadNamePrefix("sched-");
        delegate.setDaemon(true);
        delegate.setWaitForTasksToCompleteOnShutdown(true);
        delegate.setAwaitTerminationSeconds(10);
        delegate.initialize();
        log.info("定时调度器已初始化 | 池大小={} | 线程名前缀=sched- | traceId 前缀={}",
                SCHEDULER_POOL_SIZE, TraceContext.PREFIX_SCHED);
        return new TraceTaskScheduler(delegate);
    }
}
