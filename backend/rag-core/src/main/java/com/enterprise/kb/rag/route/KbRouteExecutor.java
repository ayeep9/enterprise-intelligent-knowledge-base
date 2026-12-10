package com.enterprise.kb.rag.route;

import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.security.task.DelegatingSecurityContextAsyncTaskExecutor;
import org.springframework.stereotype.Component;

import jakarta.annotation.PreDestroy;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.function.Supplier;

/**
 * 【P3-19】优先级路由专用线程池（懒加载）。
 *
 * <p><b>为什么要独立线程池</b>：串行路由里"单库超时"必须能<b>放弃等待</b>而不是把检索线程挂住；
 * 同时不能占用 P3-07 的并行线程池（{@code rag-parallel-*}）或 P3-16/P3-17 的
 * {@code rag-hybrid-*} / {@code rag-rerank-*}，否则一个慢库会把其它链路的线程吃光。</p>
 *
 * <p><b>为什么必须包 SecurityContext</b>：{@code RetrievalService.search} 内部读
 * {@code SecurityUtils.getCurrentUserId()}，纯线程池里没有安全上下文会直接抛"未登录"，
 * 表现就是"路由模式恒定返回空"（P3-07 踩过的同一个坑）。</p>
 *
 * <p><b>懒加载</b>：只有真正进入优先级串行路由才会建池，默认并行模式零开销。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class KbRouteExecutor {

    /** 线程前缀（便于 jstack / 日志区分） */
    private static final String THREAD_PREFIX = "rag-route-";

    private volatile ThreadPoolTaskExecutor pool;

    private volatile AsyncTaskExecutor executor;

    /**
     * 提交一个带安全上下文的任务。
     *
     * @param supplier 任务
     * @param <T>      结果类型
     * @return 异步结果
     */
    public <T> CompletableFuture<T> submit(Supplier<T> supplier) {
        // 【P3-19】MDC 不随线程传递：在提交线程抓一份上下文快照，任务里装回去、结束后还原，
        // 这样路由子任务内部的 HybridRetriever / RetrievalService 日志也能带上同一个 traceId。
        Map<String, String> context = MDC.getCopyOfContextMap();
        return CompletableFuture.supplyAsync(() -> {
            Map<String, String> previous = MDC.getCopyOfContextMap();
            if (context != null) {
                MDC.setContextMap(context);
            }
            try {
                return supplier.get();
            } finally {
                if (previous == null) {
                    MDC.clear();
                } else {
                    MDC.setContextMap(previous);
                }
            }
        }, executor());
    }

    /**
     * 取得（或首次创建）执行器。
     *
     * @return 执行器
     */
    private AsyncTaskExecutor executor() {
        AsyncTaskExecutor local = this.executor;
        if (local == null) {
            synchronized (this) {
                local = this.executor;
                if (local == null) {
                    ThreadPoolTaskExecutor taskExecutor = new ThreadPoolTaskExecutor();
                    taskExecutor.setCorePoolSize(2);
                    taskExecutor.setMaxPoolSize(4);
                    taskExecutor.setQueueCapacity(32);
                    taskExecutor.setKeepAliveSeconds(60);
                    taskExecutor.setThreadNamePrefix(THREAD_PREFIX);
                    taskExecutor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
                    taskExecutor.setWaitForTasksToCompleteOnShutdown(false);
                    taskExecutor.initialize();
                    this.pool = taskExecutor;
                    local = new DelegatingSecurityContextAsyncTaskExecutor(taskExecutor);
                    this.executor = local;
                    log.info("【P3-19】路由线程池初始化完成（懒加载） | 线程前缀={} | core=2 | max=4 | queue=32",
                            THREAD_PREFIX);
                }
            }
        }
        return local;
    }

    /**
     * 停机时关闭线程池（未创建过则什么都不做）。
     */
    @PreDestroy
    public void shutdown() {
        ThreadPoolTaskExecutor taskExecutor = this.pool;
        if (taskExecutor == null) {
            return;
        }
        try {
            taskExecutor.shutdown();
        } catch (RuntimeException ex) {
            log.warn("【P3-19】路由线程池关闭异常（忽略） | 原因={}", ex.getMessage());
        }
    }
}
