package com.enterprise.kb.rag.model;

import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;

/**
 * 【P4-08】ONNX 会话持有者。
 *
 * <p>把"环境单例 + 会话选项 + 超时线程 + 关闭"四件事收在一处，向量与重排两个客户端各持一个实例：</p>
 * <ul>
 *     <li><b>环境（{@link OrtEnvironment}）是 JVM 单例</b>：ORT 的 env 全局唯一，重复创建会泄漏 native 内存；</li>
 *     <li><b>线程数可配</b>：笔记本上默认 inter-op=1、intra-op=2，避免推理把 CPU 打满导致检索抖动；</li>
 *     <li><b>推理超时必须能救回来</b>：{@code Future.cancel(true)} 中断等待线程，
 *         进程不会因为一次卡死永久挂住（native 层不一定立刻停，但调用方已经拿到异常）；</li>
 *     <li><b>关停幂等</b>：Spring 容器关闭时 {@link #close()} 只生效一次，避免 double free 崩 JVM。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
public class OnnxSessionHolder implements AutoCloseable, OrtEnvironmentHolder {

    private static final OrtEnvironment ENVIRONMENT = OrtEnvironment.getEnvironment();

    private final String modelName;

    private final long inferenceTimeoutMs;

    private final AtomicBoolean closed = new AtomicBoolean(false);

    private final ExecutorService executor;

    private final OrtSession session;

    /**
     * 创建会话。
     *
     * @param modelFile      模型文件
     * @param modelName      模型标识（日志用）
     * @param intraOpThreads intra-op 线程数
     * @param interOpThreads inter-op 线程数
     * @param timeoutMs      单次推理超时
     * @throws OrtException 加载失败
     */
    public OnnxSessionHolder(Path modelFile, String modelName, int intraOpThreads, int interOpThreads,
                             long timeoutMs) throws OrtException {
        this.modelName = modelName;
        this.inferenceTimeoutMs = timeoutMs <= 0 ? 5000L : timeoutMs;
        OrtSession.SessionOptions options = new OrtSession.SessionOptions();
        options.setIntraOpNumThreads(Math.max(1, intraOpThreads));
        options.setInterOpNumThreads(Math.max(1, interOpThreads));
        options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
        this.session = ENVIRONMENT.createSession(modelFile.toString(), options);
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "onnx-" + modelName + "-1");
            thread.setDaemon(true);
            return thread;
        };
        this.executor = Executors.newSingleThreadExecutor(factory);
        log.info("【P4-08 ONNX】会话已创建 | 模型={} | 文件={} | 输入={} | 输出={} | 线程={}/{} | 超时={}ms",
                modelName, modelFile.toAbsolutePath(), session.getInputNames(), session.getOutputNames(),
                intraOpThreads, interOpThreads, this.inferenceTimeoutMs);
    }

    @Override
    public OrtEnvironment environment() {
        return ENVIRONMENT;
    }

    public OrtSession session() {
        return session;
    }

    public String modelName() {
        return modelName;
    }

    public long inferenceTimeoutMs() {
        return inferenceTimeoutMs;
    }

    public ExecutorService executor() {
        return executor;
    }

    public boolean closed() {
        return closed.get();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        executor.shutdownNow();
        try {
            executor.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try {
            session.close();
            log.info("【P4-08 ONNX】会话已释放 | 模型={}", modelName);
        } catch (OrtException e) {
            log.warn("【P4-08 ONNX】会话释放失败 | 模型={} | 原因={}", modelName, e.getMessage());
        }
    }
}
