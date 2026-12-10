package com.enterprise.kb.document.service;

/**
 * 【P2-16】上传成功后的解析任务入队入口。
 *
 * <p>文档模块只声明"创建文档成功后需要有人把它排进解析队列"这个诉求，
 * 具体用哪种调度实现（当前是 {@code ParseTaskScheduler}）由 parse 模块提供，
 * 保持依赖方向单向：document ← parse。</p>
 *
 * <p><b>为什么入队要"提交后"执行</b>：上传接口是事务方法，任务行与文档行在同一个事务里写。
 * 如果入队（写任务行 + 投递 Redis）发生在事务内，会有两个问题：
 * ① 事务提交前消费者线程看不到任务行，投递等于白发一次；
 * ② 入队靠唯一键捕获冲突来实现幂等，在事务内捕获
 * {@code DuplicateKeyException} 会把整个上传事务标记成回滚。
 * 因此实现方会在事务提交后回调（见 {@code ParseTaskEnqueuerImpl}）。</p>
 *
 * <p><b>失败不影响上传</b>：入队异常只记日志——文档已经上传成功，
 * 解析没能自动排队不该让用户看到"上传失败"；这类文档仍可由人工触发解析或旧兜底扫描接管。</p>
 *
 * @author 企业智能知识库项目组
 */
public interface DocumentParseTaskEnqueuer {

    /**
     * 文档创建成功后入队解析任务（事务提交后执行，异常不外抛）。
     *
     * @param docId 文档ID
     * @param kbId  知识库ID
     */
    void enqueueAfterUpload(Long docId, Long kbId);
}
