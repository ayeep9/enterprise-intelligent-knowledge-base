package com.enterprise.kb.common.trace;

import com.enterprise.kb.common.tracing.TracingBridge;
import com.enterprise.kb.common.web.TraceIdFilter;
import org.slf4j.MDC;

import java.util.UUID;
import java.util.concurrent.Callable;

/**
 * 【E-02】统一 MDC 跟踪上下文工具。
 *
 * <p><b>为什么需要它</b>：{@code MDC} 是 ThreadLocal，跨线程（线程池 / Pub/Sub 订阅线程 / 定时调度）
 * 默认不会传递，导致一次性请求的日志在异步环节"断链"，排障时只能靠时间戳猜。
 * 本类把对 MDC 的直接操作收敛到一处，业务代码不再裸调 {@code MDC.put/remove}。</p>
 *
 * <p><b>前缀约定</b>：
 * <ul>
 *     <li>HTTP 请求链路：32 位无横线 UUID（由 {@link com.enterprise.kb.common.web.TraceIdFilter} 生成或透传）</li>
 *     <li>定时调度：{@code sched-xxxx}（一次性生成，无法回溯到原始请求，属预期）</li>
 *     <li>消息订阅：消息体内携带的 traceId；缺失时生成 {@code pubsub-xxxx}</li>
 * </ul>
 *
 * <p><b>清理约束</b>：{@link #clear()} 只移除本类放入的 {@code traceId} 键，
 * 不动调度器 / 框架预置的其它 MDC 键，避免误删上游上下文。</p>
 *
 * @author 企业智能知识库项目组
 */
public final class TraceContext {

    /** MDC 键名，复用过滤器常量，保证与 logback pattern 一致 */
    public static final String TRACE_ID = TraceIdFilter.TRACE_ID;

    /** 定时调度链路前缀 */
    public static final String PREFIX_SCHED = "sched-";

    /** 消息订阅链路前缀 */
    public static final String PREFIX_PUBSUB = "pubsub-";

    /** 无 traceId 时的占位值（与 ErrorCode.currentTraceId 口径一致） */
    public static final String EMPTY_TRACE_ID = "-";

    private TraceContext() {
    }

    /**
     * 读取当前线程 traceId；缺失返回 {@code "-"}。
     *
     * @return traceId 或占位符
     */
    public static String current() {
        String traceId = MDC.get(TRACE_ID);
        return traceId == null || traceId.isBlank() ? EMPTY_TRACE_ID : traceId;
    }

    /**
     * 读取当前线程 traceId；缺失返回 {@code null}（用于"是否有上游链路"的判断）。
     *
     * @return traceId 或 null
     */
    public static String currentOrNull() {
        String traceId = MDC.get(TRACE_ID);
        return traceId == null || traceId.isBlank() ? null : traceId;
    }

    /**
     * 生成 traceId。
     *
     * <p>无前缀时返回 32 位无横线 UUID（与过滤器历史行为一致）；
     * 有前缀时返回 {@code 前缀-xxxxxxxx}，总长截断到 32 以内，避免日志列宽失控。</p>
     *
     * @param prefix 前缀，如 {@link #PREFIX_SCHED}
     * @return 新 traceId
     */
    public static String newTraceId(String prefix) {
        String uuid = UUID.randomUUID().toString().replace("-", "");
        if (prefix == null || prefix.isBlank()) {
            return uuid;
        }
        int keep = Math.max(8, 32 - prefix.length());
        return prefix + uuid.substring(0, Math.min(keep, uuid.length()));
    }

    /**
     * 绑定 traceId 到当前线程；空白值视为"无上游链路"，不做绑定。
     *
     * @param traceId traceId
     * @return 是否完成绑定
     */
    public static boolean bind(String traceId) {
        if (traceId == null || traceId.isBlank()) {
            return false;
        }
        MDC.put(TRACE_ID, traceId);
        return true;
    }

    /**
     * 清理当前线程的 traceId。
     */
    public static void clear() {
        MDC.remove(TRACE_ID);
    }

    /**
     * 包装 Runnable：在提交线程抓取 traceId，任务线程内绑定，finally 清理。
     *
     * <p>即使提交线程没有 traceId 也要清理——线程复用场景下，
     * 上一条任务残留的值必须被抹掉，否则会串号。</p>
     *
     * @param runnable 任务
     * @return 带上下文传递的任务
     */
    public static Runnable wrap(Runnable runnable) {
        if (runnable == null) {
            return () -> {
            };
        }
        String traceId = currentOrNull();
        Runnable task = () -> {
            try {
                bind(traceId);
                runnable.run();
            } finally {
                clear();
            }
        };
        // 【E-12】追踪开启时顺带传递父 Span（内部用 withSpan 重新入栈，日志里的 traceId/spanId 与父线程一致）；
        // 追踪关闭时 TracingBridge.active()==false，这里原样返回 task，E-02 行为逐字不变。
        return TracingBridge.wrap(task);
    }

    /**
     * 包装 Callable：语义同 {@link #wrap(Runnable)}，保留返回值与异常。
     *
     * @param callable 任务
     * @param <V>      返回类型
     * @return 带上下文传递的任务
     */
    public static <V> Callable<V> wrap(Callable<V> callable) {
        if (callable == null) {
            return () -> null;
        }
        String traceId = currentOrNull();
        Callable<V> task = () -> {
            try {
                bind(traceId);
                return callable.call();
            } finally {
                clear();
            }
        };
        return TracingBridge.wrap(task);
    }

    /**
     * 包装定时任务：不复制提交线程上下文，每次执行生成 {@code sched-} 前缀的 traceId。
     *
     * <p>定时任务与任何 HTTP 请求都不连通，复制调度线程上的残留值只会产生误导；
     * 因此这里选择"每次新生成 + 执行后清理"。</p>
     *
     * @param runnable 定时任务体
     * @return 带 traceId 的任务
     */
    public static Runnable wrapScheduled(Runnable runnable) {
        if (runnable == null) {
            return () -> {
            };
        }
        Runnable task = () -> {
            try {
                bind(newTraceId(PREFIX_SCHED));
                runnable.run();
            } finally {
                clear();
            }
        };
        // 【E-12】追踪开启且 auto-span-scheduler=true 时，每次调度执行新建根 Span；否则原样返回。
        return TracingBridge.wrapScheduled(task);
    }
}
