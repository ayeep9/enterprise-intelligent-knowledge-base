package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 【P3-34】预热任务在<b>单个实例</b>上的执行快照。
 *
 * <p>一次集群预热指令（{@code cmdId}）在每个收到指令的实例上各产生若干条快照
 * （RUNNING → SUCCESS/FAIL/CANCELLED），写入同一个 Redis Hash：</p>
 *
 * <pre>
 *   key   = {reportHashPrefix}:{cmdId}
 *   field = instanceId
 *   value = 本对象序列化后的 JSON
 * </pre>
 *
 * <p>只汇总统计与错误摘要，<b>不回放原始 query</b>：样本详情体积大，且属于检索内容，
 * 不适合放进热点 Redis 做长期观测。</p>
 *
 * @param cmdId           集群指令 ID（单实例触发时为本地生成的 UUID）
 * @param instanceId      实例标识
 * @param kbId            知识库 ID
 * @param triggerUserId   触发者（缓存 key 归属用户）
 * @param state           RUNNING / SUCCESS / FAIL / CANCELLED
 * @param totalSamples    本次任务样本总数
 * @param successCount    成功条数
 * @param failCount       失败条数
 * @param timeoutCount    超时条数
 * @param skippedCount    已存在本地缓存而跳过的条数
 * @param submitTime      任务提交时间
 * @param startTs         任务开始执行时间
 * @param endTs           任务结束时间（RUNNING 时为 0）
 * @param costMs          总耗时（毫秒）
 * @param errorSummary    错误摘要（最多 reportMaxErrorLines 条）
 * @param traceId         链路追踪 ID
 * @param securityResult  【P3-36】安全上下文处理结果，见 {@link WarmupSecurityResult}
 * @author 企业智能知识库项目组
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record WarmupInstanceReport(String cmdId,
                                   String instanceId,
                                   Long kbId,
                                   Long triggerUserId,
                                   String state,
                                   int totalSamples,
                                   int successCount,
                                   int failCount,
                                   int timeoutCount,
                                   int skippedCount,
                                   long submitTime,
                                   long startTs,
                                   long endTs,
                                   long costMs,
                                   List<String> errorSummary,
                                   String traceId,
                                   WarmupSecurityResult securityResult) {

    /** 执行中。 */
    public static final String STATE_RUNNING = "RUNNING";

    /** 正常结束（可能部分失败）。 */
    public static final String STATE_SUCCESS = "SUCCESS";

    /** 全部失败。 */
    public static final String STATE_FAIL = "FAIL";

    /** 被取消。 */
    public static final String STATE_CANCELLED = "CANCELLED";

    /**
     * 兼容构造：P3-34/P3-35 的既有上报点不带安全结果。
     *
     * <p>这些调用点要么是历史代码，要么是"根本没有安全上下文参与"的链路，
     * 统一落 {@link WarmupSecurityResult#DISABLED_BY_CONFIG}，
     * 行为与 P3-35 之前的报表完全一致，不会凭空多出失败状态。</p>
     *
     * @param cmdId         指令 ID
     * @param instanceId    实例标识
     * @param kbId          知识库
     * @param triggerUserId 触发者
     * @param state         状态
     * @param totalSamples  样本总数
     * @param successCount  成功条数
     * @param failCount     失败条数
     * @param timeoutCount  超时条数
     * @param skippedCount  跳过条数
     * @param submitTime    提交时间
     * @param startTs       开始时间
     * @param endTs         结束时间
     * @param costMs        耗时
     * @param errorSummary  错误摘要
     * @param traceId       链路 ID
     */
    public WarmupInstanceReport(String cmdId,
                                String instanceId,
                                Long kbId,
                                Long triggerUserId,
                                String state,
                                int totalSamples,
                                int successCount,
                                int failCount,
                                int timeoutCount,
                                int skippedCount,
                                long submitTime,
                                long startTs,
                                long endTs,
                                long costMs,
                                List<String> errorSummary,
                                String traceId) {
        this(cmdId, instanceId, kbId, triggerUserId, state, totalSamples, successCount, failCount,
                timeoutCount, skippedCount, submitTime, startTs, endTs, costMs, errorSummary, traceId,
                WarmupSecurityResult.DISABLED_BY_CONFIG);
    }

    /**
     * 紧凑构造：集合不可变 + 空值兜底。
     */
    public WarmupInstanceReport {
        errorSummary = errorSummary == null ? List.of() : List.copyOf(errorSummary);
        if (state == null || state.isBlank()) {
            state = STATE_RUNNING;
        }
        if (costMs < 0L) {
            costMs = 0L;
        }
        // P3-34 时期写入 Redis 的老 JSON 没有该字段，反序列化后为 null：兜底而不是抛错
        if (securityResult == null) {
            securityResult = WarmupSecurityResult.DISABLED_BY_CONFIG;
        }
    }

    /**
     * 是否已结束（非 RUNNING）。
     *
     * @return true=已结束
     */
    public boolean finished() {
        return !STATE_RUNNING.equals(state);
    }

    /**
     * 本地成功率（0~1）。
     *
     * @return 成功率
     */
    public double successRatio() {
        int total = successCount + failCount + timeoutCount;
        return total <= 0 ? 0D : (double) successCount / total;
    }

    /**
     * 端点视图。
     *
     * @return 有序字段
     */
    public Map<String, Object> view() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("cmdId", cmdId);
        body.put("instanceId", instanceId);
        body.put("kbId", kbId);
        body.put("triggerUserId", triggerUserId);
        body.put("state", state);
        body.put("totalSamples", totalSamples);
        body.put("successCount", successCount);
        body.put("failCount", failCount);
        body.put("timeoutCount", timeoutCount);
        body.put("skippedCount", skippedCount);
        body.put("submitTime", submitTime);
        body.put("startTs", startTs);
        body.put("endTs", endTs);
        body.put("costMs", costMs);
        body.put("successRatio", rounded(successRatio()));
        body.put("errorSummary", new ArrayList<>(errorSummary));
        body.put("traceId", traceId);
        // 【P3-36】原有 17 个字段顺序与语义不变，安全结果只在末尾追加
        body.put("securityResult", securityResult.code());
        body.put("securityResultText", securityResult.text());
        return body;
    }

    /**
     * 单行摘要（打日志用）。
     *
     * @return 摘要
     */
    public String summary() {
        return "cmdId=" + cmdId
                + ", instanceId=" + instanceId
                + ", state=" + state
                + ", 样本=" + totalSamples
                + ", 成功=" + successCount
                + ", 失败=" + failCount
                + ", 超时=" + timeoutCount
                + ", 耗时=" + costMs + "ms";
    }

    private static double rounded(double value) {
        return Math.round(value * 1000D) / 1000D;
    }
}
