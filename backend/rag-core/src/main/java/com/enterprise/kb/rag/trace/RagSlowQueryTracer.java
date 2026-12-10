package com.enterprise.kb.rag.trace;

import com.enterprise.kb.common.log.MaskService;
import com.enterprise.kb.common.web.TraceIdFilter;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.metrics.RagSlowQuerySample;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/**
 * 【P3-14】轻量链路追踪 + 慢查询判定。
 *
 * <p><b>为什么不用 SkyWalking / Jaeger / OTel</b>：本迭代只要回答"这条查询慢在哪一段、最近哪些慢"，
 * 采集点全部在进程内（Micrometer 指标 + 一行结构化 JSON 日志 + 固定容量环形缓冲），
 * 引入侧车/Agent 会带来部署与运维成本，超出"只做标记与内存统计"的边界。</p>
 *
 * <p><b>对业务的影响面</b>：调用方只在链路关键节点多调一次 {@code markXxx}，判定与打点全部在本类，
 * 且整段 try/catch —— 埋点异常只记一行 warn，绝不改变检索结果与异常语义。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagSlowQueryTracer {

    /** 结构化日志标识（便于日志系统按关键字切分/解析） */
    public static final String LOG_MARKER = "RAG_TRACE";

    /** 生成 traceId 的长度（与 TraceIdFilter 的 UUID 去横线口径一致） */
    private static final int TRACE_ID_LENGTH = 32;

    /**
     * 日志中 {@code kbIds} 数组最多输出的元素个数。
     *
     * <p>管理员不带 kbId 过滤时范围可能是全部知识库（实测上百个），逐个输出会把单行日志撑到几 KB；
     * 这里截断展示并额外给出 {@code kbIdCount}，既能看出"跨了多少库"，又不至于污染日志。</p>
     */
    private static final int MAX_KB_IDS_IN_LOG = 20;

    private final RagSlowQueryProperties properties;

    private final RagSlowThresholdStore thresholdStore;

    private final RagRetrievalMetrics metrics;

    private final ObjectMapper objectMapper;

    /**
     * 【D10】统一日志脱敏组件（复用 E-10 已有规则，不另写一套脱敏逻辑）。
     *
     * <p>用字段注入而非构造器注入：本类在测试里被直接 new 出来，追加构造器参数会
     * 破坏既有用例（4 参构造是 P3-14 的稳定约定）；容器里始终有该 Bean，缺失时
     * 降级为"不脱敏"（fail-open，与 MaskService 自身语义一致）。</p>
     */
    @Autowired(required = false)
    private MaskService maskService;

    /**
     * 开启一次链路追踪上下文。
     *
     * @param query          查询文本（内部按配置截断）
     * @param kbIds          本次检索的知识库范围
     * @param rewriteEnabled 是否启用查询改写（配置口径）
     * @param rerankEnabled  是否启用重排（配置口径）
     * @return 上下文（调用方持有到链路结束）
     */
    public RagTraceContext begin(String query, List<Long> kbIds, boolean rewriteEnabled, boolean rerankEnabled) {
        return new RagTraceContext(resolveTraceId(), truncateQuery(query), kbIds, rewriteEnabled, rerankEnabled,
                System.currentTimeMillis());
    }

    /**
     * 记录查询改写分段耗时。
     *
     * @param ctx    上下文
     * @param costMs 耗时
     */
    public void markRewrite(RagTraceContext ctx, long costMs) {
        if (ctx != null) {
            ctx.markRewrite(costMs);
        }
    }

    /**
     * 记录缓存读分段耗时与结果。
     *
     * @param ctx         上下文
     * @param costMs      耗时
     * @param cacheResult hit / miss / skip
     */
    public void markCache(RagTraceContext ctx, long costMs, String cacheResult) {
        if (ctx != null) {
            ctx.markCache(costMs, cacheResult);
        }
    }

    /**
     * 记录检索（向量召回 / 权限过滤 / 重排）分段耗时。
     *
     * @param ctx          上下文
     * @param vectorMs     向量召回耗时
     * @param permissionMs 权限过滤耗时
     * @param rerankMs     重排耗时
     */
    public void markRetrieval(RagTraceContext ctx, long vectorMs, long permissionMs, long rerankMs) {
        if (ctx != null) {
            ctx.markRetrieval(vectorMs, permissionMs, rerankMs);
        }
    }

    /**
     * 记录上下文裁剪分段耗时。
     *
     * @param ctx    上下文
     * @param costMs 耗时
     */
    public void markTruncate(RagTraceContext ctx, long costMs) {
        if (ctx != null) {
            ctx.markTruncate(costMs);
        }
    }

    /**
     * 结束链路：判定慢查询 → 打点 → 结构化日志。
     *
     * @param ctx       上下文
     * @param elapsedMs 链路总耗时
     * @param status    本次检索状态
     */
    public void finish(RagTraceContext ctx, long elapsedMs, String status) {
        if (ctx == null || !properties.isEnabled()) {
            return;
        }
        try {
            long total = elapsedMs > 0 ? elapsedMs : System.currentTimeMillis() - ctx.getStartAt();
            long threshold = resolveThreshold(ctx.primaryKbId());
            boolean slow = total > threshold;
            RagSlowQuerySample sample = RagSlowQuerySample.builder()
                    .timestamp(System.currentTimeMillis())
                    .traceId(ctx.getTraceId())
                    .queryText(ctx.getQueryText())
                    .kbId(ctx.primaryKbId())
                    .kbTag(ctx.kbTag())
                    .kbIds(ctx.getKbIds())
                    .elapsedMs(total)
                    .cacheResult(ctx.getCacheResult())
                    .rerankEnabled(ctx.isRerankEnabled())
                    .rewriteEnabled(ctx.isRewriteEnabled())
                    .slow(slow)
                    .rewriteMs(ctx.getRewriteMs())
                    .cacheMs(ctx.getCacheMs())
                    .vectorMs(ctx.getVectorMs())
                    .permissionMs(ctx.getPermissionMs())
                    .rerankMs(ctx.getRerankMs())
                    .truncateMs(ctx.getTruncateMs())
                    .status(status)
                    .build();
            metrics.recordSlowQuery(sample);
            if (properties.isLogEnabled()) {
                writeLog(sample, threshold);
            }
        } catch (Exception ex) {
            log.warn("【P3-14】链路追踪收尾失败（忽略，不影响检索） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 解析生效阈值：单知识库覆盖优先，否则全局默认。
     *
     * @param kbId 知识库ID（可为 null）
     * @return 阈值毫秒
     */
    public long resolveThreshold(Long kbId) {
        return thresholdStore.get(kbId).orElse(properties.getThresholdMs());
    }

    /**
     * 解析链路ID：优先复用 MDC（由 {@link TraceIdFilter} 注入），缺失时生成 32 位十六进制串。
     *
     * @return 链路ID
     */
    public String resolveTraceId() {
        String traceId = MDC.get(TraceIdFilter.TRACE_ID);
        if (traceId == null || traceId.isBlank()) {
            return UUID.randomUUID().toString().replace("-", "");
        }
        return traceId.length() > TRACE_ID_LENGTH ? traceId.substring(0, TRACE_ID_LENGTH) : traceId;
    }

    /**
     * 查询文本截断 + 脱敏（先截断再脱敏：截断可能切断号码/邮箱，脱敏在截断后的
     * 文本上仍能命中完整片段，且不会因为先脱敏再截断而露出残段）。
     *
     * <p><b>【D10】为什么必须脱敏</b>：{@code RAG_TRACE} 是 INFO 级结构化日志，
     * 查询文本常带用户手机号/邮箱，原实现直接落盘即明文泄露。这里复用 E-10 的
     * {@link MaskService}（同一套 {@code app.struct-log} 规则），不新增脱敏实现。</p>
     *
     * @param query 原始查询
     * @return 截断并脱敏后的查询
     */
    public String truncateQuery(String query) {
        if (query == null) {
            return null;
        }
        int max = Math.max(1, properties.getQueryMaxLength());
        String truncated = query.length() <= max ? query : query.substring(0, max);
        return maskService == null ? truncated : maskService.maskValue("queryText", truncated);
    }

    /**
     * 序列化为一行结构化 JSON（字段固定、顺序稳定，便于日志系统解析）。
     *
     * @param sample    采样
     * @param threshold 生效阈值
     * @return JSON 字符串
     */
    public String toJson(RagSlowQuerySample sample, long threshold) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("traceId", sample.traceId());
        root.put("queryText", sample.queryText());
        ArrayNode kbIds = root.putArray("kbIds");
        List<Long> allKbIds = sample.kbIds() == null ? List.of() : sample.kbIds();
        allKbIds.stream().limit(MAX_KB_IDS_IN_LOG).forEach(kbIds::add);
        root.put("kbIdCount", allKbIds.size());
        root.put("kbTag", sample.kbTag());
        ObjectNode costs = root.putObject("costMs");
        costs.put(RagMetricsConstant.STAGE_REWRITE, sample.rewriteMs());
        costs.put(RagMetricsConstant.STAGE_CACHE, sample.cacheMs());
        costs.put(RagMetricsConstant.STAGE_VECTOR, sample.vectorMs());
        costs.put(RagMetricsConstant.STAGE_PERMISSION_FILTER, sample.permissionMs());
        costs.put(RagMetricsConstant.STAGE_RERANK, sample.rerankMs());
        costs.put(RagMetricsConstant.STAGE_TRUNCATE, sample.truncateMs());
        costs.put(RagMetricsConstant.STAGE_TOTAL, sample.elapsedMs());
        root.put("cacheHit", sample.cacheTag());
        root.put("isRerankEnable", sample.rerankEnabled());
        root.put("isQueryRewriteEnable", sample.rewriteEnabled());
        root.put("slowFlag", sample.slow());
        root.put("slowThreshold", threshold);
        root.put("status", sample.status());
        root.put("timestamp", sample.timestamp());
        return root.toString();
    }

    /**
     * 输出结构化日志：慢查询 INFO，其余 DEBUG（避免高频查询把日志打爆）。
     *
     * @param sample    采样
     * @param threshold 生效阈值
     */
    private void writeLog(RagSlowQuerySample sample, long threshold) {
        try {
            String json = toJson(sample, threshold);
            if (sample.slow()) {
                log.info("{} {}", LOG_MARKER, json);
            } else {
                log.debug("{} {}", LOG_MARKER, json);
            }
            metrics.recordTraceLog(RagMetricsConstant.STATUS_SUCCESS);
        } catch (Exception ex) {
            metrics.recordTraceLog(RagMetricsConstant.STATUS_FAIL);
            log.warn("【P3-14】链路日志输出失败（忽略） | 原因={}", ex.getMessage());
        }
    }
}
