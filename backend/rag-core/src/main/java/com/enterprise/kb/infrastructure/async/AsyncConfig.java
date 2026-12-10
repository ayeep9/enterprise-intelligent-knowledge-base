package com.enterprise.kb.infrastructure.async;

import com.enterprise.kb.document.config.ParseProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * 异步任务配置。
 *
 * <p><b>为什么不直接用默认的 {@code SimpleAsyncTaskExecutor}</b>：
 * 它每次请求都新建线程且不复用，解析任务一多就会把线程数打爆；
 * 而且没有队列与拒绝策略，无法形成背压。</p>
 *
 * <p><b>拒绝策略的取舍</b>：这里用 {@link ThreadPoolExecutor.AbortPolicy}
 * 而不是 {@code CallerRunsPolicy}。原因是本线程池服务于 HTTP 触发接口：
 * CallerRunsPolicy 会让「提交任务的 HTTP 线程」亲自执行解析，
 * 结果 {@code POST /parse} 这个本该立即返回的接口会阻塞数十秒甚至更久，
 * 客户端超时后以为失败，实际上却在后台跑完了——语义非常混乱。
 * AbortPolicy 则会在队列满时立刻抛出拒绝异常，由业务层转换成
 * 「解析任务排队已满，请稍后重试」（30012）这种明确可重试的错误。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Configuration
@EnableAsync
@RequiredArgsConstructor
public class AsyncConfig {

    /** 文档解析线程池的 Bean 名称，{@code @Async} 注解按名称引用 */
    public static final String DOCUMENT_PARSE_EXECUTOR = "documentParseExecutor";

    /** 向量化线程池的 Bean 名称 */
    public static final String VECTORIZE_EXECUTOR = "vectorizeExecutor";

    /** 向量化线程池：任务以等待外部 API 为主（IO 密集），可以比解析池开得大一些 */
    private static final int VECTORIZE_CORE_POOL_SIZE = 2;

    private static final int VECTORIZE_MAX_POOL_SIZE = 8;

    private static final int VECTORIZE_QUEUE_CAPACITY = 200;

    private static final int VECTORIZE_AWAIT_TERMINATION_SECONDS = 60;

    private final ParseProperties parseProperties;

    /**
     * 文档解析专用线程池。
     *
     * @return 线程池执行器
     */
    @Bean(DOCUMENT_PARSE_EXECUTOR)
    public ThreadPoolTaskExecutor documentParseExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(parseProperties.getCorePoolSize());
        executor.setMaxPoolSize(parseProperties.getMaxPoolSize());
        executor.setQueueCapacity(parseProperties.getQueueCapacity());
        executor.setThreadNamePrefix("doc-parse-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        // 传递 traceId 与登录上下文（关闭技术债 R-4）
        executor.setTaskDecorator(new ContextCopyingTaskDecorator());
        // 优雅停机：等待在途解析任务结束，避免解析到一半进程退出留下 PARSING 状态
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(parseProperties.getAwaitTerminationSeconds());
        executor.initialize();

        log.info("文档解析线程池已初始化 | core={} | max={} | queue={} | 拒绝策略=AbortPolicy",
                parseProperties.getCorePoolSize(), parseProperties.getMaxPoolSize(),
                parseProperties.getQueueCapacity());
        return executor;
    }

    /**
     * 向量化专用线程池。
     *
     * <p>与解析池分开而不是共用一个：两者资源特征不同——解析吃 CPU 与内存，
     * 向量化几乎全在等 Embedding API 与 Milvus 响应。混在一起时，
     * 一批向量化任务会把解析线程占满，导致"文档传完半天不解析"。</p>
     *
     * @return 线程池执行器
     */
    @Bean(VECTORIZE_EXECUTOR)
    public ThreadPoolTaskExecutor vectorizeExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(VECTORIZE_CORE_POOL_SIZE);
        executor.setMaxPoolSize(VECTORIZE_MAX_POOL_SIZE);
        executor.setQueueCapacity(VECTORIZE_QUEUE_CAPACITY);
        executor.setThreadNamePrefix("vectorize-");
        // 与解析池一致：任务不能丢，宁可明确拒绝也不要静默丢弃
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setTaskDecorator(new ContextCopyingTaskDecorator());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(VECTORIZE_AWAIT_TERMINATION_SECONDS);
        executor.initialize();

        log.info("向量化线程池已初始化 | core={} | max={} | queue={} | 拒绝策略=AbortPolicy",
                VECTORIZE_CORE_POOL_SIZE, VECTORIZE_MAX_POOL_SIZE, VECTORIZE_QUEUE_CAPACITY);
        return executor;
    }
}
