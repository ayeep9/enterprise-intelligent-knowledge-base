package com.enterprise.kb.rag.rerank.strategy;

import java.util.List;

/**
 * 【P3-17】重排入参的"已授权范围"。
 *
 * <p><b>为什么把 query 也放进来</b>：重排的顶层接口只需要"待排分片 + 上下文"，
 * 而模型重排必须拿到原始 query 才能算相关性，权限兜底又必须拿到知识库范围。
 * 与其让每个实现各自去 {@code SecurityUtils} / {@code ThreadLocal} 里翻，
 * 不如由调用方在进入重排前一次性把"这次到底在给谁、按什么查询、排哪些库"固定下来——
 * 重排链路上不会再有第二次上下文解析，也就不会出现"取到别的请求的用户"这类事故。</p>
 *
 * <p><b>范围为空</b>：表示"不限制"（调用方未收窄），与
 * {@code RetrievalPermissionGuard} 的语义相反，所以本类提供 {@link #allows(Long)}
 * 统一判断，避免各处各写一遍 null 判断。</p>
 *
 * @param query 用户查询（可为 null，模型重排会按空串处理）
 * @param kbIds 本次检索已授权的知识库范围（可为空=不限）
 * @author 企业智能知识库项目组
 */
public record AuthorizedScope(String query, List<Long> kbIds) {

    /**
     * 构造已授权范围（对 kbIds 做空安全拷贝）。
     *
     * @param query 用户查询
     * @param kbIds 知识库范围
     * @return 范围对象
     */
    public static AuthorizedScope of(String query, List<Long> kbIds) {
        return new AuthorizedScope(query, kbIds == null ? List.of() : List.copyOf(kbIds));
    }

    /**
     * 知识库是否在授权范围内。
     *
     * @param kbId 知识库ID（可为 null）
     * @return true=允许（范围为空视为不限）
     */
    public boolean allows(Long kbId) {
        return kbIds.isEmpty() || kbId == null || kbIds.contains(kbId);
    }

    /**
     * 授权范围是否为空（不限制）。
     *
     * @return true=不限制
     */
    public boolean unrestricted() {
        return kbIds.isEmpty();
    }

    /**
     * 授权范围内的知识库数量（日志用）。
     *
     * @return 数量
     */
    public int kbCount() {
        return kbIds.size();
    }

    /**
     * 查询文本的空安全读取。
     *
     * @return 查询文本（不为 null）
     */
    public String safeQuery() {
        return query == null ? "" : query;
    }
}
