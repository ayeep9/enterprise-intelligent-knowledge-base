package com.enterprise.kb.rag.service;

import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.security.LoginUser;
import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.knowledgebase.service.KbMembershipService;
import com.enterprise.kb.rag.dto.RagSlowQueryItemVO;
import com.enterprise.kb.rag.dto.RagSlowQueryQuery;
import com.enterprise.kb.rag.dto.RagSlowQueryStatResponse;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.metrics.RagSlowQuerySample;
import com.enterprise.kb.rag.trace.RagSlowQueryProperties;
import com.enterprise.kb.rag.trace.RagSlowThresholdStore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;

/**
 * 【P3-14】慢查询统计服务：内存采样聚合 + 单知识库阈值覆盖。
 *
 * <p><b>数据源与边界</b>：</p>
 * <ul>
 *     <li>只读 {@link RagRetrievalMetrics} 的进程内环形缓冲与 5 分钟窗口快照；
 *         <b>不建表、不写 Redis、不持久化任何明细</b>；</li>
 *     <li>采样容量固定 1024，超过后覆盖最旧 —— 因此"按时间范围"是在已有采样里筛，
 *         历史趋势仍由 Prometheus 承担；</li>
 *     <li>知识库维度沿用平台统一的可读范围（{@link KbMembershipService#listAccessibleKbIds}），
 *         非管理员既不能看别人的库，也不能按别人的库筛选（直接 403）。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RagSlowQueryStatService {

    /** 管理员角色码（与平台既有约定一致） */
    private static final String ROLE_ADMIN = "ROLE_ADMIN";

    /** 复用既有管理员监控权限（不新增权限码） */
    public static final String PERM_MONITOR_VIEW = "monitor:view";

    /** 单次统计允许的最大时间跨度（小时）：内存样本无需更大范围 */
    public static final int MAX_RANGE_HOURS = 24;

    /** 未指定时间范围时的默认回溯秒数（与窗口快照口径一致） */
    public static final long DEFAULT_LOOKBACK_SECONDS = 300L;

    /** TopN 上限（防止一次拉全量） */
    public static final int TOP_N_MAX = 50;

    private final RagRetrievalMetrics metrics;

    private final RagSlowThresholdStore thresholdStore;

    private final RagSlowQueryProperties properties;

    private final KbMembershipService kbMembershipService;

    /**
     * 聚合慢查询统计。
     *
     * @param query 查询条件（可为空）
     * @return 汇总 + TopN
     */
    public RagSlowQueryStatResponse stat(RagSlowQueryQuery query) {
        try {
            LoginUser loginUser = requirePermission();
            LocalDateTime endTime = query != null && query.getEndTime() != null
                    ? query.getEndTime() : LocalDateTime.now();
            LocalDateTime startTime = query != null && query.getStartTime() != null
                    ? query.getStartTime() : endTime.minusSeconds(DEFAULT_LOOKBACK_SECONDS);
            validateRange(startTime, endTime);

            List<Long> scope = resolveKbScope(loginUser);
            Long kbId = query == null ? null : query.getKbId();
            if (kbId != null && scope != null && !scope.contains(kbId)) {
                throw new BusinessException(ResultCode.FORBIDDEN, "无权查看该知识库的检索统计");
            }
            Boolean slowOnly = query == null ? null : query.getSlowOnly();
            String cacheHit = normalizeCacheHit(query == null ? null : query.getCacheHit());
            int topN = resolveTopN(query == null ? null : query.getTopN());

            long startMs = toMillis(startTime);
            long endMs = toMillis(endTime);
            List<RagSlowQuerySample> matched = metrics.recentSlowQuerySamples().stream()
                    .filter(sample -> sample.timestamp() >= startMs && sample.timestamp() <= endMs)
                    .filter(sample -> kbId == null || (sample.kbIds() != null && sample.kbIds().contains(kbId)))
                    .filter(sample -> scope == null || (sample.kbIds() != null
                            && sample.kbIds().stream().anyMatch(scope::contains)))
                    .filter(sample -> slowOnly == null || sample.slow() == slowOnly)
                    .filter(sample -> cacheHit == null || cacheHit.equals(sample.cacheTag()))
                    .toList();

            int total = matched.size();
            int slowCount = (int) matched.stream().filter(RagSlowQuerySample::slow).count();
            long elapsedSum = matched.stream().mapToLong(RagSlowQuerySample::elapsedMs).sum();
            long maxElapsed = matched.stream().mapToLong(RagSlowQuerySample::elapsedMs).max().orElse(0L);
            double p95 = percentile95(matched.stream().map(RagSlowQuerySample::elapsedMs).sorted().toList());

            List<RagSlowQueryItemVO> topSlow = matched.stream()
                    .sorted(Comparator.comparingLong(RagSlowQuerySample::elapsedMs).reversed()
                            .thenComparing(Comparator.comparingLong(RagSlowQuerySample::timestamp).reversed()))
                    .limit(topN)
                    .map(this::toItem)
                    .toList();

            RagRetrievalMetrics.SlowWindowSnapshot window = metrics.slowWindow();
            return RagSlowQueryStatResponse.builder()
                    .startTime(startTime)
                    .endTime(endTime)
                    .retentionSamples(RagRetrievalMetrics.SLOW_SAMPLE_CAPACITY)
                    .defaultThresholdMs(properties.getThresholdMs())
                    .totalSamples(total)
                    .slowCount(slowCount)
                    .slowRate(rate(slowCount, total))
                    .avgElapsedMs(avg(elapsedSum, total))
                    .maxElapsedMs(maxElapsed)
                    .p95ElapsedMs(p95)
                    .avgRewriteMs(avg(matched.stream().mapToLong(RagSlowQuerySample::rewriteMs).sum(), total))
                    .avgCacheMs(avg(matched.stream().mapToLong(RagSlowQuerySample::cacheMs).sum(), total))
                    .avgVectorMs(avg(matched.stream().mapToLong(RagSlowQuerySample::vectorMs).sum(), total))
                    .avgPermissionMs(avg(matched.stream().mapToLong(RagSlowQuerySample::permissionMs).sum(), total))
                    .avgRerankMs(avg(matched.stream().mapToLong(RagSlowQuerySample::rerankMs).sum(), total))
                    .avgTruncateMs(avg(matched.stream().mapToLong(RagSlowQuerySample::truncateMs).sum(), total))
                    .windowRetrievalCount(window.segmentSamples())
                    .windowSlowCount(window.slowCount())
                    .windowSlowRate(rate(window.slowCount(), window.segmentSamples()))
                    .windowSlowMaxMs(window.slowMaxMs())
                    .windowAvgElapsedMs(avg(window.traceMsTotal(), window.segmentSamples()))
                    .topN(topN)
                    .topSlow(topSlow)
                    .build();
        } catch (BusinessException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            log.warn("【P3-14】慢查询统计失败（忽略明细，仅告警） | 原因={}", ex.getMessage());
            throw ex;
        }
    }

    /**
     * 读取某知识库当前生效的慢查询阈值（单库覆盖优先）。
     *
     * @param kbId 知识库ID
     * @return 生效阈值（毫秒）
     */
    public long effectiveThreshold(Long kbId) {
        return thresholdStore.get(kbId).orElse(properties.getThresholdMs());
    }

    /**
     * 读取某知识库的覆盖阈值（未覆盖返回空）。
     *
     * @param kbId 知识库ID
     * @return 覆盖阈值
     */
    public OptionalLong overrideThreshold(Long kbId) {
        return thresholdStore.get(kbId);
    }

    /**
     * 写入单知识库阈值覆盖。
     *
     * @param kbId        知识库ID
     * @param thresholdMs 阈值（毫秒，必须为正）
     * @return 生效阈值
     */
    public long saveThreshold(Long kbId, long thresholdMs) {
        if (kbId == null) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "知识库ID不能为空");
        }
        if (thresholdMs <= 0) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "慢查询阈值必须为正数（毫秒）");
        }
        try {
            thresholdStore.save(kbId, thresholdMs);
            return thresholdMs;
        } catch (IllegalStateException ex) {
            throw new BusinessException(ResultCode.PARAM_ERROR, ex.getMessage());
        }
    }

    /**
     * 删除单知识库阈值覆盖（回到全局默认）。
     *
     * @param kbId 知识库ID
     */
    public void removeThreshold(Long kbId) {
        if (kbId == null) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "知识库ID不能为空");
        }
        thresholdStore.remove(kbId);
    }

    /**
     * 权限前置校验（{@code monitor:view}），与 Controller 的 {@code @PreAuthorize} 双保险。
     *
     * @return 登录用户
     */
    private LoginUser requirePermission() {
        LoginUser loginUser = SecurityUtils.getLoginUserOrNull();
        if (loginUser == null) {
            throw new BusinessException(ResultCode.UNAUTHORIZED);
        }
        if (loginUser.getPermCodes() == null || !loginUser.getPermCodes().contains(PERM_MONITOR_VIEW)) {
            throw new BusinessException(ResultCode.FORBIDDEN,
                    "无权查看慢查询统计（缺少权限 " + PERM_MONITOR_VIEW + "）");
        }
        return loginUser;
    }

    /**
     * 知识库数据权限：管理员=全量（null），其他角色=平台统一可读范围。
     *
     * @param loginUser 登录用户
     * @return 知识库ID列表；null 表示全量
     */
    private List<Long> resolveKbScope(LoginUser loginUser) {
        if (loginUser.getRoleCodes() != null && loginUser.getRoleCodes().contains(ROLE_ADMIN)) {
            return null;
        }
        List<Long> accessible = kbMembershipService.listAccessibleKbIds(loginUser.getUserId());
        if (accessible == null) {
            return List.of();
        }
        return accessible.stream().filter(Objects::nonNull).distinct().toList();
    }

    /**
     * 时间范围保护：倒置/跨度过大直接拒绝。
     *
     * @param startTime 起始
     * @param endTime   结束
     */
    private void validateRange(LocalDateTime startTime, LocalDateTime endTime) {
        if (startTime.isAfter(endTime)) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "开始时间不能晚于结束时间");
        }
        long hours = ChronoUnit.HOURS.between(startTime, endTime);
        if (hours > MAX_RANGE_HOURS) {
            throw new BusinessException(ResultCode.PARAM_ERROR,
                    "时间跨度不能超过 " + MAX_RANGE_HOURS + " 小时（慢查询明细只保留最近的内存采样）");
        }
    }

    /**
     * 归一化缓存筛选条件（非法值按"不过滤"处理，避免历史调用方传怪值导致 500）。
     *
     * @param cacheHit 原值
     * @return 合法值或 null
     */
    private String normalizeCacheHit(String cacheHit) {
        if (cacheHit == null || cacheHit.isBlank()) {
            return null;
        }
        String value = cacheHit.trim().toLowerCase();
        return switch (value) {
            case RagMetricsConstant.CACHE_HIT, RagMetricsConstant.CACHE_MISS, RagMetricsConstant.CACHE_SKIP -> value;
            default -> {
                log.warn("【P3-14】慢查询统计忽略非法 cacheHit 过滤值 | value={}", cacheHit);
                yield null;
            }
        };
    }

    /**
     * 解析 TopN。
     *
     * @param topN 原始值
     * @return 生效值（1 ~ TOP_N_MAX）
     */
    private int resolveTopN(Integer topN) {
        int fallback = properties.getTopN() <= 0 ? 10 : properties.getTopN();
        if (topN == null) {
            return fallback;
        }
        return Math.min(Math.max(1, topN), TOP_N_MAX);
    }

    /**
     * 采样转明细。
     *
     * @param sample 采样
     * @return 明细
     */
    private RagSlowQueryItemVO toItem(RagSlowQuerySample sample) {
        return RagSlowQueryItemVO.builder()
                .traceId(sample.traceId())
                .queryText(sample.queryText())
                .kbId(sample.kbId())
                .kbIds(sample.kbIds())
                .elapsedMs(sample.elapsedMs())
                .cacheHit(sample.cacheTag())
                .rerankEnabled(sample.rerankEnabled())
                .rewriteEnabled(sample.rewriteEnabled())
                .slow(sample.slow())
                .rewriteMs(sample.rewriteMs())
                .cacheMs(sample.cacheMs())
                .vectorMs(sample.vectorMs())
                .permissionMs(sample.permissionMs())
                .rerankMs(sample.rerankMs())
                .truncateMs(sample.truncateMs())
                .status(sample.status())
                .timestamp(LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(sample.timestamp()),
                        ZoneId.systemDefault()))
                .build();
    }

    /**
     * 时间转毫秒。
     *
     * @param time 时间
     * @return 毫秒时间戳
     */
    private long toMillis(LocalDateTime time) {
        return time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    /**
     * 平均值（分母≤0 返回 0，保留 1 位小数）。
     *
     * @param sum   总和
     * @param count 个数
     * @return 平均值
     */
    private double avg(long sum, long count) {
        return count <= 0 ? 0D : Math.round(sum / (double) count * 10D) / 10D;
    }

    /**
     * 占比（分母≤0 返回 0，保留 2 位小数）。
     *
     * @param numerator   分子
     * @param denominator 分母
     * @return 占比
     */
    private double rate(long numerator, long denominator) {
        return denominator <= 0 ? 0D : Math.round(numerator / (double) denominator * 100D) / 100D;
    }

    /**
     * P95（最近秩法：升序取 ceil(n*0.95)-1）。
     *
     * @param sortedAsc 升序耗时列表
     * @return P95
     */
    private double percentile95(List<Long> sortedAsc) {
        if (sortedAsc.isEmpty()) {
            return 0D;
        }
        int index = (int) Math.ceil(sortedAsc.size() * 0.95D) - 1;
        index = Math.min(Math.max(0, index), sortedAsc.size() - 1);
        return sortedAsc.get(index);
    }
}
