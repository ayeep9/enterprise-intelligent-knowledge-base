package com.enterprise.kb.infrastructure.db;

/**
 * 批量写入失败的统一异常。
 *
 * <p><b>为什么需要它</b>：批量写入可能在第 2 批才失败，此时前 1 批已经执行。
 * 若只把底层异常原样抛出，日志里看不到"失败的是第几批、已经写进去多少条"，
 * 排查时只能靠猜。这里统一归类为"批量写入失败"，消息带批次上下文。</p>
 *
 * <p><b>关键约束</b>：原始异常必须作为 {@code cause} 保留——
 * {@link DeadlockRetryExecutor#isDeadlock(Throwable)} 是沿 cause 链识别的，
 * 一旦把死锁异常"拍平"成新异常类型而不挂 cause，R-22 的兜底重试就会失效。
 * 单元测试 {@code BatchWriteExecutorTest} 专门守护这一点。</p>
 *
 * @author 企业智能知识库项目组
 */
public class BatchWriteException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public BatchWriteException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * 构造带批次上下文的写入失败异常。
     *
     * @param action       动作描述（用于日志定位）
     * @param batchNo      失败的批次序号（从 1 开始）
     * @param totalBatches 总批次数
     * @param batchSize    本批条数
     * @param writtenRows  进入本批之前已成功写入的条数
     * @param cause        原始异常（必须保留，供死锁重试识别）
     * @return 批量写入失败异常
     */
    public static BatchWriteException of(String action, int batchNo, int totalBatches,
                                         int batchSize, int writtenRows, RuntimeException cause) {
        String message = String.format(
                "批量写入失败 | 操作=%s | 失败批次=%d/%d | 本批条数=%d | 已成功写入=%d 条 | 原因=%s",
                action, batchNo, totalBatches, batchSize, writtenRows, rootCauseMessage(cause));
        return new BatchWriteException(message, cause);
    }

    /**
     * 取异常链最底层的原因信息，避免只看到一层无信息量的包装。
     *
     * @param ex 异常
     * @return 原因描述
     */
    private static String rootCauseMessage(Throwable ex) {
        Throwable cause = ex;
        int depth = 0;
        while (cause.getCause() != null && cause.getCause() != cause && depth++ < 10) {
            cause = cause.getCause();
        }
        String message = cause.getMessage();
        return (message == null || message.isBlank()) ? cause.getClass().getSimpleName() : message;
    }
}
