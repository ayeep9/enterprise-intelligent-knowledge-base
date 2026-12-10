package com.enterprise.kb.document.config;

import com.enterprise.kb.infrastructure.async.ContextCopyingTaskDecorator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * 【P2-22】文档快照清理专用线程池。
 *
 * <p><b>为什么单独开一个池</b>：清理是"低频、可能较长"的后台任务，
 * 与解析池（吃 CPU/内存）、向量化池（等外部 API）的资源特征都不同；
 * 混用会让一次全表清理把解析任务挤在后面。</p>
 *
 * <p><b>为什么用 {@link ContextCopyingTaskDecorator}</b>：手动清理是管理员在请求线程里发起的，
 * 而清理在异步线程执行、结束时才写审计日志。没有上下文传递，
 * 审计里的"操作人"就会永远是匿名；加上装饰器后手动清理能记到真实发起人，
 * 定时任务（本来就没有登录上下文）仍记为匿名——这正是我们想要的区分。</p>
 *
 * <p><b>为什么是单线程 + 大队列</b>：同一时刻只应有一个清理任务（分布式锁已经保证了这一点），
 * 队列只是给"锁已释放但上一个任务的收尾还在跑"留一点缓冲，因此容量取 10 足够。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Configuration
public class DocSnapshotCleanExecutorConfig {

    /** 清理线程池 Bean 名称 */
    public static final String EXECUTOR_NAME = "docSnapshotCleanExecutor";

    /** 优雅停机等待在途清理结束的秒数 */
    private static final int AWAIT_TERMINATION_SECONDS = 30;

    /**
     * 快照清理线程池。
     *
     * @return 线程池执行器
     */
    @Bean(EXECUTOR_NAME)
    public ThreadPoolTaskExecutor docSnapshotCleanExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(10);
        executor.setThreadNamePrefix("snapshot-clean-");
        executor.setTaskDecorator(new ContextCopyingTaskDecorator());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(AWAIT_TERMINATION_SECONDS);
        executor.initialize();
        log.info("文档快照清理线程池已初始化 | core=1 | max=1 | queue=10 | 线程前缀=snapshot-clean-");
        return executor;
    }
}
