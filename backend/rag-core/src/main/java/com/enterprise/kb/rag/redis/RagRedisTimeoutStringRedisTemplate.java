package com.enterprise.kb.rag.redis;

import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.data.redis.serializer.RedisSerializer;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.function.Supplier;

/**
 * 【P3-23】带全局超时的 {@link StringRedisTemplate}。
 *
 * <p>为什么在模板层改造，而不是去改 30 个 Store 的每一行调用：Spring Data Redis 的
 * 所有操作（{@code opsForValue().get(...)}、{@code delete(...)}、脚本 {@code execute(...)}、
 * 管道 {@code executePipelined(...)}）最终都会汇入 {@link RedisTemplate#execute(RedisCallback, boolean, boolean)}
 * 这一条通道。只在这一层包超时，就能**一处改造、全链路生效**，且完全不动各业务类的签名与代码。</p>
 *
 * <p>实现细节：</p>
 * <ul>
 *   <li>用 {@link ThreadLocal} 标记「已进入包装」，避免 {@code execute(action)} → {@code execute(action, true)}
 *       → {@code execute(action, true, false)} 的逐层调用被重复包装（重复包装会嵌套线程池、放大延迟）；</li>
 *   <li>超时/异常由 {@link RagRedisTimeoutWrapper} 统一记录与打点，本类只做通道桥接；</li>
 *   <li>全局开关关闭或调用方 {@link RagRedisTimeoutWrapper#suppress()} 时自动放行，
 *       行为与改造前完全一致（只有 Lettuce 自身 timeout 兜底）。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
public class RagRedisTimeoutStringRedisTemplate extends StringRedisTemplate {

    /** 当前线程是否已在包装器内部（防止逐层入口重复包装） */
    private static final ThreadLocal<Integer> DEPTH = ThreadLocal.withInitial(() -> 0);

    /** 超时包装器 */
    private final transient RagRedisTimeoutWrapper wrapper;

    /** 【P3-24】批量读代理（懒创建，避免高频路径重复生成代理对象） */
    private transient volatile ValueOperations<String, String> batchAwareValueOps;

    /**
     * 构造。
     *
     * @param connectionFactory Redis 连接工厂
     * @param wrapper           超时包装器
     */
    public RagRedisTimeoutStringRedisTemplate(RedisConnectionFactory connectionFactory, RagRedisTimeoutWrapper wrapper) {
        super(connectionFactory);
        this.wrapper = wrapper;
    }

    /**
     * 【P3-24】返回带批量预取穿透的 {@link ValueOperations}。
     *
     * <p>只拦截单 key 的 {@code get(Object)}：命中请求上下文预取结果时直接返回本地值（含 null），
     * 其余所有方法原样委托给父模板，因此写、批量读、脚本、管道的行为与 P3-23 完全一致。</p>
     *
     * @return ValueOperations
     */
    @Override
    public ValueOperations<String, String> opsForValue() {
        ValueOperations<String, String> current = batchAwareValueOps;
        if (current != null) {
            return current;
        }
        ValueOperations<String, String> delegate = super.opsForValue();
        ValueOperations<String, String> proxy = createBatchAwareValueOps(delegate);
        batchAwareValueOps = proxy;
        return proxy;
    }

    /**
     * 生成批量读代理。
     *
     * <p>【P3-25】在同一个代理上追加写侧拦截：只认 {@code set(K,V)}、{@code set(K,V,long,TimeUnit)}、
     * {@code set(K,V,Duration)}、{@code setEx(K,long,V)} 四种重载，命中缓冲条件时入队并返回
     * （{@code set} 的返回值为 void，代理返回 null 即等价于"已提交"）；其余方法一律原样委派。</p>
     *
     * @param delegate 真实实现
     * @return 代理
     */
    @SuppressWarnings("unchecked")
    private ValueOperations<String, String> createBatchAwareValueOps(ValueOperations<String, String> delegate) {
        return (ValueOperations<String, String>) Proxy.newProxyInstance(
                RagRedisTimeoutStringRedisTemplate.class.getClassLoader(),
                new Class<?>[]{ValueOperations.class},
                (proxy, method, args) -> {
                    if ("get".equals(method.getName()) && args != null && args.length == 1 && args[0] instanceof String key) {
                        RagRedisBatchContext context = RagRedisBatchContext.current();
                        if (context != null && !context.skipped() && context.depth() == 0 && context.covers(key)) {
                            return context.value(key);
                        }
                    }
                    if (isWriteMethod(method.getName()) && args != null && args.length >= 2 && args[0] instanceof String key) {
                        if (tryBufferWrite(method.getName(), key, args)) {
                            return null;
                        }
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException ex) {
                        throw ex.getCause();
                    }
                });
    }

    /**
     * 【P3-25】是否为写侧拦截目标。
     *
     * @param name 方法名
     * @return true 表示需要判断能否缓冲
     */
    private boolean isWriteMethod(String name) {
        return "set".equals(name) || "setEx".equals(name);
    }

    /**
     * 【P3-25】尝试把一次写命令放入请求级写队列。
     *
     * <p>只有"存在请求上下文、写 pipeline 已启用、key 不在排除前缀、当前不在刷写中"四个条件同时满足才入队；
     * 任一不满足即返回 false，由调用方走原有单条超时链路——因此开关关闭时行为与 P3-24 完全一致。</p>
     *
     * @param methodName 方法名
     * @param key        key
     * @param args       参数
     * @return true 表示已入队（调用方应直接返回）
     */
    private boolean tryBufferWrite(String methodName, String key, Object[] args) {
        if (!(args[1] instanceof String value)) {
            return false;
        }
        RagRedisBatchContext context = RagRedisBatchContext.current();
        if (context == null || context.isWriteExcluded(key)) {
            return false;
        }
        long ttlSeconds = resolveTtlSeconds(methodName, args);
        if (!context.enqueueWrite(new RagRedisWriteOp(key, value, ttlSeconds))) {
            return false;
        }
        try {
            context.tryFlushWrite(com.enterprise.kb.rag.metrics.RagMetricsConstant.FLUSH_REASON_AUTO_THRESHOLD);
        } catch (RuntimeException exception) {
            log.warn("【P3-25】写 pipeline 阈值刷写失败（忽略，请求结束会兜底） | 原因={}", exception.getMessage());
        }
        return true;
    }

    /**
     * 【P3-25】解析过期秒数（0 表示不过期）。
     *
     * <p>只做秒级归一：{@code set(K,V,Duration)} 与 {@code set(K,V,long,TimeUnit)} 都换算成秒传给
     * {@code SETEX}，亚秒级精度在这里没有业务意义，且能与 Lettuce 的 setEx 完全对齐。</p>
     *
     * @param methodName 方法名
     * @param args       参数
     * @return 过期秒数
     */
    private long resolveTtlSeconds(String methodName, Object[] args) {
        if ("setEx".equals(methodName)) {
            return args[1] instanceof Number number ? Math.max(0L, number.longValue()) : 0L;
        }
        if (args.length == 4 && args[2] instanceof Number number && args[3] instanceof java.util.concurrent.TimeUnit unit) {
            return Math.max(0L, unit.toSeconds(number.longValue()));
        }
        if (args.length == 3 && args[2] instanceof java.time.Duration duration) {
            return Math.max(0L, duration.getSeconds());
        }
        return 0L;
    }

    /**
     * 所有 {@code opsFor*}、{@code delete}、{@code expire}、{@code hasKey}、{@code keys} 的必经通道。
     *
     * @param action           Redis 回调
     * @param exposeConnection 是否暴露原生连接
     * @param pipeline         是否管道模式
     * @param <T>              返回类型
     * @return 执行结果
     */
    @Override
    public <T> T execute(RedisCallback<T> action, boolean exposeConnection, boolean pipeline) {
        return wrap(describe(action), () -> super.execute(action, exposeConnection, pipeline));
    }

    /**
     * 粘性连接通道（部分批量/事务场景会用到）。
     *
     * @param action Redis 回调
     * @param <T>    返回类型（需可关闭）
     * @return 执行结果
     */
    @Override
    public <T extends java.io.Closeable> T executeWithStickyConnection(RedisCallback<T> action) {
        return wrap(describe(action), () -> super.executeWithStickyConnection(action));
    }

    /**
     * Lua 脚本通道。
     *
     * @param script 脚本
     * @param keys   key 列表
     * @param args   参数
     * @param <T>    返回类型
     * @return 执行结果
     */
    @Override
    public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
        return wrap("script", () -> super.execute(script, keys, args));
    }

    /**
     * Lua 脚本通道（自定义序列化器）。
     *
     * @param script          脚本
     * @param argsSerializer  参数序列化器
     * @param resultSerializer 结果序列化器
     * @param keys            key 列表
     * @param args            参数
     * @param <T>             返回类型
     * @return 执行结果
     */
    @Override
    public <T> T execute(RedisScript<T> script,
                         RedisSerializer<?> argsSerializer,
                         RedisSerializer<T> resultSerializer,
                         List<String> keys,
                         Object... args) {
        return wrap("script", () -> super.execute(script, argsSerializer, resultSerializer, keys, args));
    }

    /**
     * 统一的包装入口。
     *
     * @param description 描述
     * @param body        实际执行体
     * @param <T>         返回类型
     * @return 执行结果
     */
    private <T> T wrap(String description, Supplier<T> body) {
        if (DEPTH.get() > 0) {
            return body.get();
        }
        return wrapper.execute(RagRedisTimeoutWrapper.OP_COMMAND, description, null, () -> {
            int previous = DEPTH.get();
            DEPTH.set(previous + 1);
            try {
                return body.get();
            } finally {
                DEPTH.set(previous);
            }
        });
    }

    /**
     * 由回调类型生成描述（不抓堆栈，避免高频路径开销）。
     *
     * @param action Redis 回调
     * @return 描述
     */
    private String describe(Object action) {
        if (action == null) {
            return "unknown";
        }
        String name = action.getClass().getSimpleName();
        return name.isEmpty() ? action.getClass().getName() : name;
    }
}
