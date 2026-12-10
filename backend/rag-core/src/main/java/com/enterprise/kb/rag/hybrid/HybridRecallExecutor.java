package com.enterprise.kb.rag.hybrid;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.security.task.DelegatingSecurityContextAsyncTaskExecutor;
import org.springframework.stereotype.Component;

import jakarta.annotation.PreDestroy;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.function.Supplier;

/**
 * 【P3-16】双路召回线程池（自带 SecurityContext 传播）。
 *
 * <p><b>为什么必须单独一个池</b>：双路召回是"每次检索都要跑两个异步任务"的高频路径。
 * 如果借用异步任务（文档解析/向量化）的线程池，一次大批量解析就会把检索线程饿死；
 * 反过来这个专用小池也只服务检索，互不拖累。</p>
 *
 * <p><b>为什么必须传播 SecurityContext</b>：向量一路最终调用
 * {@code RetrievalService.search}，里面要读 {@code SecurityUtils.getCurrentUserId()} 做权限裁剪；
 * 裸线程池里 SecurityContext 为空会直接抛「未登录或登录已过期」——P3-07 的多库并行检索
 * 就踩过这个坑（结果恒定为空）。这里用 {@link DelegatingSecurityContextAsyncTaskExecutor}
 * 在提交时捕获上下文、执行完成后恢复，从根上避免同类问题。</p>
 *
 * <p><b>拒绝策略</b>：队列满时由调用线程执行（{@code CallerRunsPolicy}）。
 * 检索宁可慢一点也不能丢任务——丢任务会让"双路召回"悄悄退化成单路，且没有任何报错。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class HybridRecallExecutor {

    /** 线程名前缀，便于在 jstack / 日志里区分检索线程 */
    private static final String THREAD_PREFIX = "rag-hybrid-";

    private final ThreadPoolTaskExecutor pool;

    private final AsyncTaskExecutor executor;

    public HybridRecallExecutor() {
        ThreadPoolTaskExecutor taskExecutor = new ThreadPoolTaskExecutor();
        taskExecutor.setCorePoolSize(4);
        taskExecutor.setMaxPoolSize(8);
        taskExecutor.setQueueCapacity(128);
        taskExecutor.setKeepAliveSeconds(60);
        taskExecutor.setThreadNamePrefix(THREAD_PREFIX);
        taskExecutor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        // 检索是"随请求结束"的短任务，关闭时不等待存量任务，避免停机被拖住
        taskExecutor.setWaitForTasksToCompleteOnShutdown(false);
        taskExecutor.initialize();
        this.pool = taskExecutor;
        this.executor = new DelegatingSecurityContextAsyncTaskExecutor(taskExecutor);
    }

    /**
     * 提交一路召回任务。
     *
     * @param supplier 召回逻辑
     * @param <T>      结果类型
     * @return 异步结果（超时由调用方控制）
     */
    public <T> CompletableFuture<T> submit(Supplier<T> supplier) {
        return CompletableFuture.supplyAsync(supplier, executor);
    }

    /**
     * 容器关闭时释放线程池（显式声明，避免依赖 Bean 销毁顺序）。
     */
    @PreDestroy
    public void shutdown() {
        try {
            pool.shutdown();
        } catch (Exception ex) {
            log.warn("【P3-16】混合检索线程池关闭失败（忽略） | 原因={}", ex.getMessage());
        }
    }
}
