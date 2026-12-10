package com.enterprise.kb.rag.service;

import com.enterprise.kb.rag.caching.RagCacheKey;
import com.enterprise.kb.rag.rewrite.RagRewriteClient;
import com.enterprise.kb.rag.rewrite.RagRewriteConfig;
import com.enterprise.kb.rag.rewrite.RagRewriteConfigStore;
import com.enterprise.kb.rag.rewrite.RagRewriteProperties;
import com.enterprise.kb.rag.rewrite.RagRewriteResponse;
import com.enterprise.kb.rag.rewrite.RagRewriteStrategy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 【P3-04】查询改写服务：检索<b>前置可选环节</b>（远端改写 + 双开关 + 降级 + 配置指纹）。
 *
 * <p>链路：原始 Query →【本环节】→ 归一化&amp;缓存判断 → 向量召回 → 权限兜底 → Rerank → 缓存写入。
 * 本环节只影响"送入检索的 query 列表"，不改变召回、权限、缓存与重排的内部逻辑。</p>
 *
 * <p><b>降级</b>：超时/报错/返回格式异常 → 直接使用原始 query 继续检索，只记失败指标与日志。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RagRewriteService {

    /** 状态：成功 */
    public static final String STATUS_SUCCESS = "success";

    /** 状态：失败（已降级为原始 query） */
    public static final String STATUS_FAIL = "fail";

    /** 状态：跳过 */
    public static final String STATUS_SKIP = "skip";

    private final RagRewriteProperties properties;

    private final RagRewriteConfigStore configStore;

    private final RagRewriteClient client;

    /**
     * 判断某知识库是否启用改写。
     *
     * @param kbId 知识库ID
     * @return true=启用
     */
    public boolean enabledFor(Long kbId) {
        if (!properties.isEnabled() || !properties.configured()) {
            return false;
        }
        return configStore.get(kbId).map(RagRewriteConfig::isEnabled).orElse(true);
    }

    /**
     * 解析该知识库生效的策略。
     *
     * @param kbId 知识库ID
     * @return 策略名
     */
    public String resolveStrategy(Long kbId) {
        String perKb = configStore.get(kbId).map(RagRewriteConfig::getStrategy).orElse(null);
        return RagRewriteStrategy.normalize(perKb == null || perKb.isBlank() ? properties.getStrategy() : perKb);
    }

    /**
     * 执行查询改写（可选前置步骤）。
     *
     * @param query 原始查询
     * @param kbId  知识库ID
     * @return 改写结果（queries 恒非空：失败/跳过时为 [原始 query]）
     */
    public RewriteOutcome rewrite(String query, Long kbId) {
        List<String> origin = List.of(query);
        if (!properties.isEnabled() || !properties.configured()) {
            return RewriteOutcome.skipped(origin, resolveStrategy(kbId), "未启用或未配置改写服务");
        }
        RagRewriteConfig config = configStore.get(kbId).orElse(null);
        if (config != null && !config.isEnabled()) {
            return RewriteOutcome.skipped(origin, resolveStrategy(kbId), "该知识库已关闭查询改写");
        }
        String strategy = resolveStrategy(kbId);
        int maxSub = resolveMaxSubQueries(config);

        long startAt = System.currentTimeMillis();
        try {
            RagRewriteResponse response = client.rewrite(query, strategy, maxSub);
            long cost = System.currentTimeMillis() - startAt;
            List<String> rewritten = normalize(response == null ? List.of() : response.effectiveQueries(),
                    query, strategy, maxSub);
            if (rewritten.isEmpty()) {
                log.warn("【P3-04】改写返回为空/格式异常，降级为原始 query | kbId={} | 策略={}", kbId, strategy);
                return RewriteOutcome.failed(origin, strategy, cost, "改写返回为空或格式异常");
            }
            log.info("【P3-04】查询改写成功 | kbId={} | 策略={} | 原始=「{}」 | 改写={} 条 | 耗时={}ms",
                    kbId, strategy, query, rewritten.size(), cost);
            return RewriteOutcome.success(rewritten, strategy, cost);
        } catch (Exception ex) {
            long cost = System.currentTimeMillis() - startAt;
            log.warn("【P3-04】查询改写失败，降级为原始 query | kbId={} | 策略={} | 耗时={}ms | 原因={}",
                    kbId, strategy, cost, ex.getMessage());
            return RewriteOutcome.failed(origin, strategy, cost, ex.getMessage());
        }
    }

    /**
     * 改写策略指纹（参与 P3-02 缓存 key：策略变更 → 旧缓存自动失效）。
     *
     * @param kbIds 本次检索范围
     * @return 指纹短哈希
     */
    public String configFingerprint(List<Long> kbIds) {
        StringBuilder sb = new StringBuilder(properties.configFingerprint());
        if (kbIds != null) {
            for (Long kbId : kbIds.stream().filter(Objects::nonNull).distinct().sorted().toList()) {
                RagRewriteConfig config = configStore.get(kbId).orElse(null);
                sb.append(';').append(kbId).append('=').append(config == null ? "follow"
                        : (config.isEnabled() ? "on" : "off") + ":" + RagRewriteStrategy.normalize(config.getStrategy())
                        + ":" + config.getMaxSubQueries());
            }
        }
        return RagCacheKey.sha256(sb.toString()).substring(0, 16);
    }

    /**
     * 清洗改写结果（去空、去重、限制条数；simple 只留 1 条）。
     *
     * @param raw      远端返回
     * @param original 原始 query
     * @param strategy 策略
     * @param maxSub   上限
     * @return 查询列表
     */
    private List<String> normalize(List<String> raw, String original, String strategy, int maxSub) {
        Set<String> distinct = new LinkedHashSet<>();
        for (String item : raw) {
            if (item == null) {
                continue;
            }
            String value = item.strip().replaceAll("\s+", " ");
            if (!value.isEmpty()) {
                distinct.add(value);
            }
        }
        if (distinct.isEmpty()) {
            return List.of();
        }
        List<String> result = new ArrayList<>(distinct);
        if (RagRewriteStrategy.SIMPLE.equals(strategy)) {
            String chosen = result.stream().filter(value -> !value.equalsIgnoreCase(original)).findFirst()
                    .orElse(result.get(0));
            return List.of(chosen);
        }
        return result.size() > maxSub ? result.subList(0, maxSub) : result;
    }

    /**
     * 解析该知识库生效的子查询上限。
     *
     * @param config 知识库配置（可空）
     * @return 上限
     */
    private int resolveMaxSubQueries(RagRewriteConfig config) {
        int perKb = config == null ? 0 : config.getMaxSubQueries();
        int value = perKb > 0 ? perKb : properties.getMaxSubQueries();
        return Math.max(1, value);
    }

    /**
     * 改写结果。
     *
     * @param queries  送入检索的查询列表（恒非空；失败/跳过时为原始 query）
     * @param strategy 生效策略
     * @param status   状态（success / fail / skip）
     * @param costMs   耗时
     * @param reason   失败/跳过原因
     * @author 企业智能知识库项目组
     */
    public record RewriteOutcome(List<String> queries, String strategy, String status, long costMs, String reason) {

        /**
         * 跳过。
         *
         * @param queries  原始 query
         * @param strategy 策略
         * @param reason   原因
         * @return 结果
         */
        static RewriteOutcome skipped(List<String> queries, String strategy, String reason) {
            return new RewriteOutcome(queries, strategy, STATUS_SKIP, 0L, reason);
        }

        /**
         * 失败（已降级）。
         *
         * @param queries  原始 query
         * @param strategy 策略
         * @param costMs   耗时
         * @param reason   原因
         * @return 结果
         */
        static RewriteOutcome failed(List<String> queries, String strategy, long costMs, String reason) {
            return new RewriteOutcome(queries, strategy, STATUS_FAIL, costMs, reason);
        }

        /**
         * 成功。
         *
         * @param queries  改写后的查询列表
         * @param strategy 策略
         * @param costMs   耗时
         * @return 结果
         */
        static RewriteOutcome success(List<String> queries, String strategy, long costMs) {
            return new RewriteOutcome(queries, strategy, STATUS_SUCCESS, costMs, null);
        }
    }
}
