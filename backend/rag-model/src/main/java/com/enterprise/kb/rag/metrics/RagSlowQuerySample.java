package com.enterprise.kb.rag.metrics;

import lombok.Builder;

import java.util.List;

/**
 * 【P3-14】一次检索链路的分段耗时采样（进程内内存对象，不落库、不进 Redis）。
 *
 * <p><b>为什么需要它</b>：看板的窗口快照只能给出"总量 / 平均 / 最大"，无法回答
 * "最近哪些请求慢、慢在哪一段"。本采样对象是慢查询统计接口（TopN + 多维筛选）的数据源，
 * 由 {@link RagRetrievalMetrics} 保存在固定容量环形缓冲里（容量 1024，写满即覆盖最旧样本），
 * 因此内存占用恒定、无定时任务、无持久化。</p>
 *
 * <p><b>脱敏口径</b>：{@code queryText} 由调用方截断到 200 字符（与 P3-01 检索日志同口径），
 * 本对象不保存任何分片正文。</p>
 *
 * @param timestamp      采样时间（毫秒）
 * @param traceId        链路ID（来自 MDC；缺失时由 tracing 组件生成）
 * @param queryText      查询文本（≤200 字符）
 * @param kbId           主知识库ID（多库检索时为第一个库；无库时为 null）
 * @param kbTag          指标口径的知识库标签（单库=库ID，多库=multi，未指定=none）
 * @param kbIds          本次检索涉及的知识库ID列表
 * @param elapsedMs      总耗时
 * @param cacheResult    缓存结果（hit / miss / skip）
 * @param rerankEnabled  本次是否启用重排
 * @param rewriteEnabled 本次是否启用查询改写
 * @param slow           是否判定为慢查询
 * @param rewriteMs      改写分段耗时
 * @param cacheMs        缓存读分段耗时
 * @param vectorMs       向量召回分段耗时
 * @param permissionMs   权限过滤分段耗时
 * @param rerankMs       重排分段耗时
 * @param truncateMs     上下文裁剪分段耗时
 * @param status         本次检索状态（success / empty / vector_error / permission_denied 等）
 * @author 企业智能知识库项目组
 */
@Builder
public record RagSlowQuerySample(long timestamp,
                                 String traceId,
                                 String queryText,
                                 Long kbId,
                                 String kbTag,
                                 List<Long> kbIds,
                                 long elapsedMs,
                                 String cacheResult,
                                 boolean rerankEnabled,
                                 boolean rewriteEnabled,
                                 boolean slow,
                                 long rewriteMs,
                                 long cacheMs,
                                 long vectorMs,
                                 long permissionMs,
                                 long rerankMs,
                                 long truncateMs,
                                 String status) {

    /** 知识库标签兜底值：未指定知识库 */
    public static final String KB_TAG_NONE = "none";

    /** 知识库标签：多库检索 */
    public static final String KB_TAG_MULTI = "multi";

    /**
     * 缓存标签（保证指标维度不为 null）。
     *
     * @return hit / miss / skip
     */
    public String cacheTag() {
        return cacheResult == null ? RagMetricsConstant.CACHE_SKIP : cacheResult;
    }
}
