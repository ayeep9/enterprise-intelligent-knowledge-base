package com.enterprise.kb.document.service;

/**
 * 【P2-16】一次文档解析的执行结果。
 *
 * <p>引入它的原因：P2-16 的任务调度器必须知道"这次解析到底成功了没有、失败原因是什么、
 * 堆栈在哪"，才能正确回写任务表状态；而旧链路（{@code parseAsync}）是"发出去就不管"的
 * 异步语义，失败信息只落在文档表上。用同一个执行体返回结构化结果，
 * 两条链路就能共享同一份解析业务代码，不需要复制一份。</p>
 *
 * @param success 是否执行成功（{@link #skipped()} 也算成功：任务无需执行，而不是失败）
 * @param skipped 是否被跳过（文档已删除等"没有可做的事"的情况）
 * @param message 失败原因或跳过说明
 * @param stack   失败堆栈（完整现场，可为空）
 * @author 企业智能知识库项目组
 */
public record ParseOutcome(boolean success, boolean skipped, String message, String stack) {

    /**
     * 解析成功。
     *
     * @return 成功结果
     */
    public static ParseOutcome ok() {
        return new ParseOutcome(true, false, null, null);
    }

    /**
     * 跳过（文档已不存在等）：不算失败，不进入重试与死信。
     *
     * @param message 跳过说明
     * @return 跳过结果
     */
    public static ParseOutcome skipped(String message) {
        return new ParseOutcome(true, true, message, null);
    }

    /**
     * 解析失败。
     *
     * @param message 失败原因
     * @param stack   失败堆栈
     * @return 失败结果
     */
    public static ParseOutcome failure(String message, String stack) {
        return new ParseOutcome(false, false, message, stack);
    }
}
