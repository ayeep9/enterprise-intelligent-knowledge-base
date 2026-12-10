package com.enterprise.kb.rag.service;

import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.security.LoginUser;
import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.knowledgebase.service.KbMembershipService;
import com.enterprise.kb.rag.dto.RagQualityFailStatVO;
import com.enterprise.kb.rag.dto.RagQualityKbStatVO;
import com.enterprise.kb.rag.dto.RagQualityOverviewVO;
import com.enterprise.kb.rag.dto.RagQualityStatQuery;
import com.enterprise.kb.rag.dto.RagQualityTrendVO;
import com.enterprise.kb.rag.mapper.RagQualityStatMapper;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;

/**
 * 【P3-10】检索质量统计服务（<b>纯只读</b>）。
 *
 * <p><b>三条硬约束</b>：</p>
 * <ol>
 *     <li><b>只读</b>：只调用统计 Mapper 的聚合查询，不触碰检索历史的写入、
 *         反馈的写入/更新/删除（本服务没有任何 insert/update/delete）；</li>
 *     <li><b>查询保护</b>：时间范围永远是必填（未传则补"最近 7 天"），且**单次最多 90 天**——
 *         超大范围聚合会拖垮数据库，因此在服务层直接拒绝；</li>
 *     <li><b>数据权限</b>：管理员看全量；其他角色（知识库管理员）下推
 *         {@link KbMembershipService#listAccessibleKbIds} 的可读知识库范围，
 *         范围为空时直接返回空结果、<b>不发起任何 SQL</b>。</li>
 * </ol>
 *
 * <p><b>数值安全</b>：所有比例都走 {@link #rate(long, long)}，分母为 0 时返回 {@code null}
 * （JSON 里是 {@code null}，不是 {@code NaN}——后者不是合法 JSON，会让前端解析失败）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class RagQualityStatService {

    /** 本看板所需权限码 */
    public static final String PERM_QUALITY_VIEW = "rag:quality:view";

    /** 单次查询允许的最大时间跨度（天） */
    public static final int MAX_RANGE_DAYS = 90;

    /** 未指定时间范围时的默认跨度（天，含今天） */
    public static final int DEFAULT_RANGE_DAYS = 7;

    private final RagQualityStatMapper statMapper;

    private final KbMembershipService kbMembershipService;

    private final RagRetrievalMetrics metrics;

    private final ObjectMapper objectMapper;

    public RagQualityStatService(RagQualityStatMapper statMapper,
                                 KbMembershipService kbMembershipService,
                                 RagRetrievalMetrics metrics,
                                 ObjectMapper objectMapper) {
        this.statMapper = statMapper;
        this.kbMembershipService = kbMembershipService;
        this.metrics = metrics;
        this.objectMapper = objectMapper;
    }

    // ------------------------------------------------------------------
    // 四个只读统计
    // ------------------------------------------------------------------

    /**
     * 总览大盘指标。
     *
     * @param query 查询条件（时间范围可空=最近 7 天）
     * @return 总览
     */
    public RagQualityOverviewVO overview(RagQualityStatQuery query) {
        try {
            StatContext ctx = prepare(query);
            RagQualityOverviewVO result = ctx.emptyScope()
                    ? emptyOverview()
                    : statMapper.selectOverview(ctx.start(), ctx.end(), ctx.kbIdsJson());
            metrics.recordQualityQuery(RagMetricsConstant.STATUS_SUCCESS);
            return finishOverview(result == null ? new RagQualityOverviewVO() : result, ctx);
        } catch (RuntimeException ex) {
            metrics.recordQualityQuery(RagMetricsConstant.STATUS_FAIL);
            throw ex;
        }
    }

    /**
     * 按日趋势（折线图）。
     *
     * @param query 查询条件
     * @return 每日数据点（升序）
     */
    public List<RagQualityTrendVO> trend(RagQualityStatQuery query) {
        try {
            StatContext ctx = prepare(query);
            List<RagQualityTrendVO> rows = ctx.emptyScope()
                    ? List.of()
                    : statMapper.selectTrendByDay(ctx.start(), ctx.end(), ctx.kbIdsJson());
            metrics.recordQualityQuery(RagMetricsConstant.STATUS_SUCCESS);
            return rows == null ? List.of() : rows;
        } catch (RuntimeException ex) {
            metrics.recordQualityQuery(RagMetricsConstant.STATUS_FAIL);
            throw ex;
        }
    }

    /**
     * 按知识库维度统计（表格）。
     *
     * @param query 查询条件
     * @return 各知识库统计（检索量倒序）
     */
    public List<RagQualityKbStatVO> kbStat(RagQualityStatQuery query) {
        try {
            StatContext ctx = prepare(query);
            List<RagQualityKbStatVO> rows = ctx.emptyScope()
                    ? List.of()
                    : statMapper.selectKbStat(ctx.start(), ctx.end(), ctx.kbIds());
            if (rows == null) {
                rows = List.of();
            }
            // 每个库的点赞率在服务层统一算（分母为 0 → null）
            for (RagQualityKbStatVO row : rows) {
                row.setLikeRate(rate(row.getLikeCount(), row.getLikeCount() + row.getDislikeCount()));
                if (row.getKbName() == null) {
                    row.setKbName("知识库 " + row.getKbId());
                }
            }
            metrics.recordQualityQuery(RagMetricsConstant.STATUS_SUCCESS);
            return rows;
        } catch (RuntimeException ex) {
            metrics.recordQualityQuery(RagMetricsConstant.STATUS_FAIL);
            throw ex;
        }
    }

    /**
     * 检索失败分布统计。
     *
     * @param query 查询条件
     * @return 状态分布与占比
     */
    public RagQualityFailStatVO failStat(RagQualityStatQuery query) {
        try {
            StatContext ctx = prepare(query);
            RagQualityFailStatVO vo = ctx.emptyScope()
                    ? new RagQualityFailStatVO()
                    : statMapper.selectFailStat(ctx.start(), ctx.end(), ctx.kbIdsJson());
            metrics.recordQualityQuery(RagMetricsConstant.STATUS_SUCCESS);
            return finishFailStat(vo == null ? new RagQualityFailStatVO() : vo);
        } catch (RuntimeException ex) {
            metrics.recordQualityQuery(RagMetricsConstant.STATUS_FAIL);
            throw ex;
        }
    }

    // ------------------------------------------------------------------
    // 内部：上下文解析与参数保护
    // ------------------------------------------------------------------

    /**
     * 解析统计上下文（权限 → 时间窗口 → 知识库范围），并完成全部参数保护。
     *
     * @param query 查询条件
     * @return 统计上下文
     */
    private StatContext prepare(RagQualityStatQuery query) {
        LoginUser loginUser = requirePermission();
        LocalDateTime endTime = query != null && query.getEndTime() != null
                ? query.getEndTime() : LocalDateTime.now();
        LocalDateTime startTime = query != null && query.getStartTime() != null
                ? query.getStartTime() : endTime.minusDays(DEFAULT_RANGE_DAYS - 1L);
        validateRange(startTime, endTime);

        List<Long> kbIds = resolveKbScope(loginUser);
        String kbIdsJson = serializeKbIds(kbIds);
        int days = (int) (ChronoUnit.DAYS.between(startTime, endTime) + 1L);
        return new StatContext(loginUser, startTime, endTime, days, kbIds, kbIdsJson);
    }

    /**
     * 权限前置校验（{@code rag:quality:view}）。
     *
     * <p>与 Controller 的 {@code @PreAuthorize} 构成双保险：服务被其它入口（内部调用、定时任务）
     * 复用时，权限不会被绕过。</p>
     *
     * @return 登录用户
     */
    private LoginUser requirePermission() {
        LoginUser loginUser = SecurityUtils.getLoginUserOrNull();
        if (loginUser == null) {
            throw new BusinessException(ResultCode.UNAUTHORIZED);
        }
        if (loginUser.getPermCodes() == null || !loginUser.getPermCodes().contains(PERM_QUALITY_VIEW)) {
            throw new BusinessException(ResultCode.FORBIDDEN,
                    "无权查看检索质量看板（缺少权限 " + PERM_QUALITY_VIEW + "）");
        }
        return loginUser;
    }

    /**
     * 知识库数据权限：管理员=全量（返回 null 表示不加条件）；
     * 其他角色=平台统一的可读知识库范围（公开 + 自有 + 被授权）。
     *
     * @param loginUser 登录用户
     * @return 知识库ID列表；{@code null} 表示全量
     */
    private List<Long> resolveKbScope(LoginUser loginUser) {
        if (isAdmin(loginUser)) {
            return null;
        }
        List<Long> accessible = kbMembershipService.listAccessibleKbIds(loginUser.getUserId());
        if (accessible == null) {
            return List.of();
        }
        return accessible.stream().filter(Objects::nonNull).distinct().toList();
    }

    /**
     * 时间范围保护：倒置直接拒绝；<b>含首尾超过 {@value #MAX_RANGE_DAYS} 天</b>直接拒绝。
     *
     * <p>用"含首尾天数"而不是"时间差"作口径：前端快捷选项"近 90 天"= 今天往前推 89 天，
     * 含首尾正好 90 天，必须放行；再往前一天就是 91 天，必须拦下。</p>
     *
     * @param startTime 起始
     * @param endTime   结束
     */
    private void validateRange(LocalDateTime startTime, LocalDateTime endTime) {
        if (startTime.isAfter(endTime)) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "开始时间不能晚于结束时间");
        }
        long days = ChronoUnit.DAYS.between(startTime, endTime) + 1L;
        if (days > MAX_RANGE_DAYS) {
            throw new BusinessException(ResultCode.PARAM_ERROR,
                    "查询时间范围不能超过 " + MAX_RANGE_DAYS + " 天（当前为 " + days + " 天）");
        }
    }

    /**
     * 知识库范围序列化为 JSON 数组（供 {@code JSON_OVERLAPS} 使用）。
     *
     * @param kbIds 知识库ID列表
     * @return JSON 字符串；{@code null} 表示全量（不加条件）
     */
    private String serializeKbIds(List<Long> kbIds) {
        if (kbIds == null) {
            return null;
        }
        if (kbIds.isEmpty()) {
            // 空范围：返回 "[]" 而不是 null —— 绝不退化成"全量查询"
            return "[]";
        }
        try {
            return objectMapper.writeValueAsString(kbIds);
        } catch (Exception ex) {
            log.warn("【P3-10】知识库范围序列化失败（按无权限处理） | 原因={}", ex.getMessage());
            return "[]";
        }
    }

    /**
     * 比例计算（安全除）。
     *
     * @param numerator   分子
     * @param denominator 分母
     * @return 比例（保留 4 位小数）；分母 ≤ 0 时返回 {@code null}
     */
    private Double rate(long numerator, long denominator) {
        if (denominator <= 0L) {
            return null;
        }
        return Math.round((double) numerator / denominator * 10000.0D) / 10000.0D;
    }

    /**
     * 判断是否管理员。
     *
     * @param loginUser 登录用户
     * @return true=管理员
     */
    private boolean isAdmin(LoginUser loginUser) {
        return loginUser.getRoleCodes() != null && loginUser.getRoleCodes().contains("ROLE_ADMIN");
    }

    /**
     * 回填总览的派生字段与统计区间（统一出口，保证口径只写一遍）。
     *
     * @param vo  数据库聚合结果
     * @param ctx 统计上下文
     * @return 回填后的总览
     */
    private RagQualityOverviewVO finishOverview(RagQualityOverviewVO vo, StatContext ctx) {
        vo.setFeedbackCount(vo.getLikeCount() + vo.getDislikeCount());
        vo.setAbnormalCount(vo.getPartialFailCount() + vo.getFailCount());
        vo.setLikeRate(rate(vo.getLikeCount(), vo.getLikeCount() + vo.getDislikeCount()));
        vo.setAbnormalRate(rate(vo.getAbnormalCount(), vo.getTotalCount()));
        vo.setFeedbackRate(rate(vo.getFeedbackCount(), vo.getTotalCount()));
        vo.setStartTime(ctx.start());
        vo.setEndTime(ctx.end());
        vo.setDays(ctx.days());
        return vo;
    }

    /**
     * 回填失败分布的派生比例。
     *
     * @param vo 数据库聚合结果
     * @return 回填后的失败统计
     */
    private RagQualityFailStatVO finishFailStat(RagQualityFailStatVO vo) {
        vo.setPartialFailRate(rate(vo.getPartialFailCount(), vo.getTotalCount()));
        vo.setFailRate(rate(vo.getFailCount(), vo.getTotalCount()));
        vo.setAbnormalRate(rate(vo.getPartialFailCount() + vo.getFailCount(), vo.getTotalCount()));
        return vo;
    }

    /**
     * 空总览（无任何可读知识库时的占位，全部计数为 0、比例为 null）。
     *
     * @return 空总览
     */
    private RagQualityOverviewVO emptyOverview() {
        return new RagQualityOverviewVO();
    }

    /**
     * 统计上下文。
     *
     * @param loginUser 登录用户
     * @param start     起始时间
     * @param end       结束时间
     * @param days      区间天数（含首尾）
     * @param kbIds     知识库范围（{@code null}=全量）
     * @param kbIdsJson 知识库范围 JSON（{@code null}=全量）
     * @author 企业智能知识库项目组
     */
    private record StatContext(LoginUser loginUser, LocalDateTime start, LocalDateTime end, int days,
                               List<Long> kbIds, String kbIdsJson) {

        /**
         * 知识库范围是否为空（无任何可读知识库 → 值得直接返回空结果，不发起 SQL）。
         *
         * @return true=空范围
         */
        boolean emptyScope() {
            return kbIds != null && kbIds.isEmpty();
        }
    }
}
