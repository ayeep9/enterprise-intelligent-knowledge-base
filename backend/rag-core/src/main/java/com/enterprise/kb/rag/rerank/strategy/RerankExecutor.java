package com.enterprise.kb.rag.rerank.strategy;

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
 * 【P3-17】模型重排线程池（自带 SecurityContext 传播）。
 *
 * <p><b>为什么必须独立于召回线程池</b>：模型重排是<b>串在检索线程后面</b>的一跳外部 HTTP，
 * 慢的时候能吃掉整个检索预算。如果和 {@code HybridRecallExecutor}（两路召回）共用，
 * 一次模型超时就会把召回线程一起堵住，两路召回拿不到线程只能走
 * {@code CallerRunsPolicy} 退回同步执行——"并行检索"名存实亡。
 * 池子分开后，最坏情况是"重排变慢"，而不是"召回不并行"。</p>
 *
 * <p><b>传播 SecurityContext</b>：模型重排调用链上若再做知识库级权限复核，
 * 需要当前登录用户；裸线程池里上下文为空会直接判"未登录"。这里用
 * {@link DelegatingSecurityContextAsyncTaskExecutor} 在提交时捕获、执行后恢复，
 * 与 P3-16 召回线程池保持同一套做法。</p>
 *
 * <p><b>拒绝策略</b>：队列满由调用线程执行（{@code CallerRunsPolicy}）——
 * 重排可以慢，但不能静默丢弃；丢任务等于悄悄退回"不重排"，且日志里没有痕迹。</p>
 *
 * <p><b>P3-18 懒加载</b>：线程池在<b>第一次提交任务</b>时才创建（volatile 双检），
 * 这样"重排默认关闭"的部署里一个线程都不会起；而配置热刷新（Nacos 把策略从
 * none 推成 model_rerank）只影响读取到的超时/批参数，<b>不会销毁重建线程池</b>——
 * 池子是进程级资源，跟着配置刷新抖动只会制造任务丢弃与内存碎片。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class RerankExecutor {

    /** 线程名前缀，便于 jstack / 日志区分重排线程 */
    private static final String THREAD_PREFIX = "rag-rerank-";

    /** 懒加载的线程池（首次 submit 时创建；@PreDestroy 时释放） */
    private volatile ThreadPoolTaskExecutor pool;

    /** 带上下文传播的执行器（与 pool 同时创建） */
    private volatile AsyncTaskExecutor executor;

    /**
     * 提交一次重排任务。
     *
     * @param supplier 重排逻辑
     * @param <T>      结果类型
     * @return 异步结果（超时与 cancel 由调用方控制）
     */
    public <T> CompletableFuture<T> submit(Supplier<T> supplier) {
        return CompletableFuture.supplyAsync(supplier, executor());
    }

    /**
     * 取执行器（首次访问时初始化）。
     *
     * @return 执行器
     */
    private AsyncTaskExecutor executor() {
        AsyncTaskExecutor current = executor;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            if (executor == null) {
                ThreadPoolTaskExecutor taskExecutor = new ThreadPoolTaskExecutor();
                // 重排只占"每次检索一跳"，池子比召回池更小：2 个常驻足以覆盖正常 QPS 下的并发
                taskExecutor.setCorePoolSize(2);
                taskExecutor.setMaxPoolSize(4);
                taskExecutor.setQueueCapacity(32);
                taskExecutor.setKeepAliveSeconds(60);
                taskExecutor.setThreadNamePrefix(THREAD_PREFIX);
                taskExecutor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
                // 检索随请求结束，关闭时不等待存量任务，避免停机被拖住
                taskExecutor.setWaitForTasksToCompleteOnShutdown(false);
                taskExecutor.initialize();
                this.pool = taskExecutor;
                this.executor = new DelegatingSecurityContextAsyncTaskExecutor(taskExecutor);
                log.info("【P3-18】重排线程池初始化完成（懒加载） | 线程前缀={} | core=2 | max=4 | queue=32",
                        THREAD_PREFIX);
            }
            return executor;
        }
    }

    /**
     * 容器关闭时释放线程池（从未使用过则什么都不做）。
     */
    @PreDestroy
    public void shutdown() {
        ThreadPoolTaskExecutor current = pool;
        if (current == null) {
            return;
        }
        try {
            current.shutdown();
        } catch (Exception ex) {
            log.warn("【P3-17】重排线程池关闭失败（忽略） | 原因={}", ex.getMessage());
        }
    }
}
