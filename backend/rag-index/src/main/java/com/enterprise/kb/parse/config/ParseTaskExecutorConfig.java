package com.enterprise.kb.parse.config;

import com.enterprise.kb.infrastructure.async.ContextCopyingTaskDecorator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * 【P2-16】解析任务调度的两个线程池。
 *
 * <p><b>为什么是两个池而不是一个</b>：调度要求"单次执行有时间上限"，
 * 而超时必须由<b>另一个线程</b>等待才能发现——如果消费者线程自己执行解析，
 * 它只能等到解析返回，永远无法"到点判定超时"（这也是旧链路里
 * "解析卡死后文档永久停在解析中"的根因之一）。因此拆成：</p>
 * <ul>
 *     <li><b>消费池</b>（{@code parseTaskConsumerExecutor}）：负责任务生命周期——
 *         抢锁、原子抢占、提交执行、等待超时、回写状态；</li>
 *     <li><b>执行池</b>（{@code parseTaskRunnerExecutor}）：真正跑解析，让消费线程可以
 *         {@code Future.get(timeout)} 感知超时。</li>
 * </ul>
 *
 * <p><b>两个池的规模都用同一组配置</b>（{@code consumer-threads} / {@code queue-capacity}）：
 * 消费线程与执行线程是 1:1 配对的（每个消费线程最多等一个执行线程），
 * 池子一大一小只会让等待侧变成瓶颈，因此刻意保持对称。</p>
 *
 * <p><b>拒绝策略</b>：统一用 {@link ThreadPoolExecutor.AbortPolicy}。
 * 任务被拒绝时调度器会把任务退回延迟队列并打 WARN 日志，
 * <b>绝不静默丢弃</b>（{@code DiscardPolicy} 那种"无声丢任务"是调度系统的头号事故源）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Configuration
@RequiredArgsConstructor
public class ParseTaskExecutorConfig {

    /** 消费线程池 Bean 名称 */
    public static final String CONSUMER_EXECUTOR = "parseTaskConsumerExecutor";

    /** 解析执行线程池 Bean 名称 */
    public static final String RUNNER_EXECUTOR = "parseTaskRunnerExecutor";

    /** 优雅停机等待时长（秒）：让在途解析收尾，避免任务停在运行中 */
    private static final int AWAIT_TERMINATION_SECONDS = 60;

    private final ParseTaskProperties properties;

    /**
     * 消费线程池。
     *
     * @return 线程池执行器
     */
    @Bean(CONSUMER_EXECUTOR)
    public ThreadPoolTaskExecutor parseTaskConsumerExecutor() {
        return buildExecutor("parse-task-consumer-", "消费池");
    }

    /**
     * 解析执行线程池。
     *
     * @return 线程池执行器
     */
    @Bean(RUNNER_EXECUTOR)
    public ThreadPoolTaskExecutor parseTaskRunnerExecutor() {
        return buildExecutor("parse-task-run-", "执行池");
    }

    /**
     * 按统一配置构造线程池（core = max = consumer-threads，有界队列 + AbortPolicy）。
     *
     * @param threadPrefix 线程名前缀
     * @param label        日志标签
     * @return 线程池执行器
     */
    private ThreadPoolTaskExecutor buildExecutor(String threadPrefix, String label) {
        int threads = Math.max(1, properties.getConsumerThreads());
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(threads);
        executor.setMaxPoolSize(threads);
        executor.setQueueCapacity(Math.max(1, properties.getQueueCapacity()));
        executor.setThreadNamePrefix(threadPrefix);
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        // 传递 traceId（与解析线程池同一装饰器），便于把调度日志与请求日志串起来
        executor.setTaskDecorator(new ContextCopyingTaskDecorator());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(AWAIT_TERMINATION_SECONDS);
        executor.initialize();

        log.info("解析任务{}已初始化 | 线程数={} | 队列容量={} | 拒绝策略=AbortPolicy",
                label, threads, properties.getQueueCapacity());
        return executor;
    }
}
