package com.enterprise.kb.common.env;

import com.enterprise.kb.common.error.ErrorCode;
import com.enterprise.kb.common.trace.TraceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 【E-06】健康检查器基类：统一处理<b>重试</b>、<b>超时</b>、<b>日志</b>、<b>异常收敛</b>。
 *
 * <p>子类只实现 {@link #doCheck(int)}，返回成功描述或直接抛异常；重试与"把异常翻译成
 * {@link HealthResult} "由本类完成，避免 5 个实现各写一遍 try/catch 而口径不一致。</p>
 *
 * <p><b>日志格式</b>固定为：
 * {@code 【E-06 ENV-PRECHECK】组件探测 | component=mysql | strong=true | attempt=1/2 | cost=12ms | result=UP | message=...}，
 * 并自动带上 E-02 的 traceId，便于把"启动失败"与同一次部署的其它日志串起来。</p>
 *
 * @author 企业智能知识库项目组
 */
public abstract class AbstractHealthChecker implements HealthChecker {

    /** 预检日志固定前缀（大盘/告警按此 grep） */
    public static final String LOG_TAG = "【E-06 ENV-PRECHECK】";

    private static final Logger log = LoggerFactory.getLogger(AbstractHealthChecker.class);

    private final String component;

    private final boolean strong;

    /** 重试次数（不含首次） */
    private final int retryCount;

    /** 重试间隔 */
    private final long retryBackoffMs;

    /**
     * 构造。
     *
     * @param component      组件名
     * @param strong         是否强依赖
     * @param retryCount     重试次数（不含首次）
     * @param retryBackoffMs 重试间隔（毫秒）
     */
    protected AbstractHealthChecker(String component, boolean strong, int retryCount, long retryBackoffMs) {
        this.component = component;
        this.strong = strong;
        this.retryCount = Math.max(0, retryCount);
        this.retryBackoffMs = Math.max(0L, retryBackoffMs);
    }

    @Override
    public final String component() {
        return component;
    }

    @Override
    public final boolean strong() {
        return strong;
    }

    @Override
    public final HealthResult check(int timeoutMs) {
        long start = System.currentTimeMillis();
        int attempts = retryCount + 1;
        String lastMessage = "not-executed";
        ErrorCode lastCode = ErrorCode.DEPENDENCY_UNAVAILABLE;
        for (int attempt = 1; attempt <= attempts; attempt++) {
            long attemptStart = System.currentTimeMillis();
            try {
                String detail = doCheck(timeoutMs);
                long cost = System.currentTimeMillis() - start;
                log.info("{}组件探测 | component={} | strong={} | attempt={}/{} | cost={}ms | result=UP | message={} | traceId={}",
                        LOG_TAG, component, strong, attempt, attempts, cost, detail, TraceContext.current());
                return HealthResult.up(component, cost, detail);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                lastMessage = "interrupted";
                lastCode = ErrorCode.DEPENDENCY_TIMEOUT;
                break;
            } catch (Exception ex) {
                lastMessage = rootMessage(ex);
                lastCode = mapErrorCode(ex);
                long attemptCost = System.currentTimeMillis() - attemptStart;
                boolean last = attempt >= attempts;
                log.warn("{}组件探测失败 | component={} | strong={} | attempt={}/{} | cost={}ms | result=DOWN | message={} | traceId={}",
                        LOG_TAG, component, strong, attempt, attempts, attemptCost, lastMessage, TraceContext.current());
                if (!last) {
                    try {
                        Thread.sleep(retryBackoffMs);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        return HealthResult.down(component, System.currentTimeMillis() - start, lastMessage, lastCode);
    }

    /**
     * 执行真正的探测。
     *
     * @param timeoutMs 连接超时（毫秒）
     * @return 成功描述（如 {@code PING -> PONG}）
     * @throws Exception 探测失败
     */
    protected abstract String doCheck(int timeoutMs) throws Exception;

    /**
     * 把异常映射成统一错误码：超时类归 50001，其余归 50002。
     *
     * @param ex 异常
     * @return 错误码
     */
    private ErrorCode mapErrorCode(Exception ex) {
        String name = ex.getClass().getSimpleName().toLowerCase();
        String message = ex.getMessage() == null ? "" : ex.getMessage().toLowerCase();
        if (name.contains("timeout") || message.contains("timed out") || message.contains("timeout")) {
            return ErrorCode.DEPENDENCY_TIMEOUT;
        }
        return ErrorCode.DEPENDENCY_UNAVAILABLE;
    }

    /**
     * 取最内层异常消息，避免日志里只有包装异常类名。
     *
     * @param ex 异常
     * @return 根因消息（截断到 200 字符）
     */
    private String rootMessage(Throwable ex) {
        Throwable current = ex;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        String message = current.getMessage() == null ? current.getClass().getSimpleName() : current.getMessage();
        return message.length() <= 200 ? message : message.substring(0, 200) + "…";
    }
}
