package com.enterprise.kb.rag;

import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.security.LoginUser;
import com.enterprise.kb.knowledgebase.service.KbMembershipService;
import com.enterprise.kb.rag.dto.RagQualityFailStatVO;
import com.enterprise.kb.rag.dto.RagQualityKbStatVO;
import com.enterprise.kb.rag.dto.RagQualityOverviewVO;
import com.enterprise.kb.rag.dto.RagQualityStatQuery;
import com.enterprise.kb.rag.mapper.RagQualityStatMapper;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.service.RagQualityStatService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P3-10】检索质量统计服务单元测试。
 *
 * <p>覆盖需求指定的四类：<b>时间范围拦截（>90 天）</b>、<b>分母为 0 的点赞率保护</b>、
 * <b>知识库管理员数据权限过滤</b>、<b>参数校验（结束早于开始）</b>；
 * 另覆盖权限前置校验、空范围短路、默认窗口、派生比例与埋点。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-10：检索质量统计服务")
@org.junit.jupiter.api.Tag("unit")
class RagQualityStatServiceTest {

    private static final long ADMIN_ID = 9201L;

    private static final long MANAGER_ID = 9202L;

    private final RagQualityStatMapper statMapper = mock(RagQualityStatMapper.class);

    private final KbMembershipService kbMembershipService = mock(KbMembershipService.class);

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private final RagRetrievalMetrics metrics = new RagRetrievalMetrics(registry);

    private RagQualityStatService service;

    @BeforeEach
    void setUp() {
        service = new RagQualityStatService(statMapper, kbMembershipService, metrics, new ObjectMapper());
        login(ADMIN_ID, "ROLE_ADMIN", true);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    // ==================================================================
    // 权限前置校验
    // ==================================================================

    @Test
    @DisplayName("TC-Q1：无 rag:quality:view 权限 → 20002，且不发起任何统计 SQL")
    void shouldRejectWithoutPermission() {
        login(MANAGER_ID, "ROLE_KB_MANAGER", false);

        assertThatThrownBy(() -> service.overview(null))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.FORBIDDEN.getCode());
        verify(statMapper, never()).selectOverview(any(), any(), any());
        // 被拒绝的请求计入失败埋点
        assertThat(counterValue(RagMetricsConstant.STATUS_FAIL)).isEqualTo(1.0D);
    }

    @Test
    @DisplayName("TC-Q2：未登录 → 20001")
    void anonymousShouldBeRejected() {
        SecurityContextHolder.clearContext();
        assertThatThrownBy(() -> service.trend(null))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.UNAUTHORIZED.getCode());
    }

    // ==================================================================
    // 时间范围保护
    // ==================================================================

    @Test
    @DisplayName("TC-Q3：时间范围超过 90 天 → 10001，且不发起统计 SQL")
    void shouldRejectRangeOverNinetyDays() {
        RagQualityStatQuery query = range(LocalDateTime.now().minusDays(91), LocalDateTime.now());

        assertThatThrownBy(() -> service.overview(query))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.PARAM_ERROR.getCode());
        verify(statMapper, never()).selectOverview(any(), any(), any());
        assertThat(counterValue(RagMetricsConstant.STATUS_FAIL)).isEqualTo(1.0D);
    }

    @Test
    @DisplayName("TC-Q4：恰好 90 天（含首尾）允许查询；91 天被拦截")
    void shouldAllowExactlyNinetyDays() {
        LocalDateTime end = LocalDateTime.now();
        RagQualityStatQuery query = range(end.minusDays(89), end);
        when(statMapper.selectOverview(any(), any(), any())).thenReturn(new RagQualityOverviewVO());

        RagQualityOverviewVO vo = service.overview(query);

        verify(statMapper).selectOverview(eq(query.getStartTime()), eq(query.getEndTime()), isNull());
        assertThat(vo).isNotNull();
        assertThat(vo.getDays()).isEqualTo(90);

        // 再往前一天就是 91 天（含首尾），必须拦下
        RagQualityStatQuery over = range(end.minusDays(90), end);
        assertThatThrownBy(() -> service.overview(over))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.PARAM_ERROR.getCode());
    }

    @Test
    @DisplayName("TC-Q5：结束时间早于开始时间 → 10001")
    void shouldRejectReversedRange() {
        RagQualityStatQuery query = range(LocalDateTime.now(), LocalDateTime.now().minusDays(1));

        assertThatThrownBy(() -> service.failStat(query))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.PARAM_ERROR.getCode());
        verify(statMapper, never()).selectFailStat(any(), any(), any());
    }

    @Test
    @DisplayName("TC-Q6：不传时间范围时默认最近 7 天（含今天）")
    void shouldDefaultToLastSevenDays() {
        when(statMapper.selectOverview(any(), any(), any())).thenReturn(new RagQualityOverviewVO());

        RagQualityOverviewVO vo = service.overview(null);

        ArgumentCaptor<LocalDateTime> start = ArgumentCaptor.forClass(LocalDateTime.class);
        ArgumentCaptor<LocalDateTime> end = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(statMapper).selectOverview(start.capture(), end.capture(), isNull());
        assertThat(ChronoUnit.DAYS.between(start.getValue(), end.getValue())).isEqualTo(6L);
        assertThat(vo.getDays()).isEqualTo(7);
    }

    // ==================================================================
    // 数值保护
    // ==================================================================

    @Test
    @DisplayName("TC-Q7：分母为 0 时比例返回 null（不出现 NaN/Infinity）")
    void rateShouldBeNullWhenDenominatorIsZero() {
        RagQualityOverviewVO row = RagQualityOverviewVO.builder().totalCount(0).likeCount(0).dislikeCount(0).build();
        when(statMapper.selectOverview(any(), any(), any())).thenReturn(row);

        RagQualityOverviewVO vo = service.overview(range(LocalDateTime.now().minusDays(1), LocalDateTime.now()));

        assertThat(vo.getLikeRate()).as("无反馈 → 点赞率为 null").isNull();
        assertThat(vo.getAbnormalRate()).isNull();
        assertThat(vo.getFeedbackRate()).isNull();
        assertThat(vo.getFeedbackCount()).isZero();
        assertThat(vo.getAbnormalCount()).isZero();
    }

    @Test
    @DisplayName("TC-Q8：有数据时派生指标计算正确（点赞率/异常占比/覆盖率）")
    void derivedMetricsShouldBeCalculated() {
        RagQualityOverviewVO row = RagQualityOverviewVO.builder()
                .totalCount(10).validCount(7).partialFailCount(2).failCount(1)
                .likeCount(6).dislikeCount(2).build();
        when(statMapper.selectOverview(any(), any(), any())).thenReturn(row);

        RagQualityOverviewVO vo = service.overview(range(LocalDateTime.now().minusDays(1), LocalDateTime.now()));

        assertThat(vo.getFeedbackCount()).isEqualTo(8);
        assertThat(vo.getAbnormalCount()).isEqualTo(3);
        assertThat(vo.getLikeRate()).isEqualTo(0.75D);
        assertThat(vo.getAbnormalRate()).isEqualTo(0.3D);
        assertThat(vo.getFeedbackRate()).isEqualTo(0.8D);
    }

    @Test
    @DisplayName("TC-Q9：失败分布比例与 0 保护")
    void failStatShouldCalculateRates() {
        when(statMapper.selectFailStat(any(), any(), any())).thenReturn(RagQualityFailStatVO.builder()
                .totalCount(8).successCount(6).partialFailCount(1).failCount(1).build());

        RagQualityFailStatVO vo = service.failStat(range(LocalDateTime.now().minusDays(1), LocalDateTime.now()));

        assertThat(vo.getPartialFailRate()).isEqualTo(0.125D);
        assertThat(vo.getFailRate()).isEqualTo(0.125D);
        assertThat(vo.getAbnormalRate()).isEqualTo(0.25D);

        when(statMapper.selectFailStat(any(), any(), any())).thenReturn(new RagQualityFailStatVO());
        RagQualityFailStatVO empty = service.failStat(range(LocalDateTime.now().minusDays(1), LocalDateTime.now()));
        assertThat(empty.getAbnormalRate()).isNull();
    }

    // ==================================================================
    // 数据权限
    // ==================================================================

    @Test
    @DisplayName("TC-Q10：管理员统计全量 —— 知识库条件为 null（不加过滤）")
    void adminShouldQueryAllKnowledgeBases() {
        when(statMapper.selectOverview(any(), any(), any())).thenReturn(new RagQualityOverviewVO());

        service.overview(range(LocalDateTime.now().minusDays(1), LocalDateTime.now()));

        verify(statMapper).selectOverview(any(), any(), isNull());
        verify(kbMembershipService, never()).listAccessibleKbIds(any());
    }

    @Test
    @DisplayName("TC-Q11：知识库管理员下推可读知识库范围（SQL 条件为 [7,8]）")
    void managerShouldPushDownAccessibleScope() {
        login(MANAGER_ID, "ROLE_KB_MANAGER", true);
        when(kbMembershipService.listAccessibleKbIds(MANAGER_ID)).thenReturn(List.of(7L, 8L));
        when(statMapper.selectOverview(any(), any(), anyString())).thenReturn(new RagQualityOverviewVO());
        when(statMapper.selectKbStat(any(), any(), any())).thenReturn(List.of());

        service.overview(range(LocalDateTime.now().minusDays(1), LocalDateTime.now()));
        service.kbStat(range(LocalDateTime.now().minusDays(1), LocalDateTime.now()));

        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(statMapper).selectOverview(any(), any(), json.capture());
        assertThat(json.getValue()).isEqualTo("[7,8]");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Long>> kbIds = ArgumentCaptor.forClass(List.class);
        verify(statMapper).selectKbStat(any(), any(), kbIds.capture());
        assertThat(kbIds.getValue()).containsExactly(7L, 8L);
    }

    @Test
    @DisplayName("TC-Q12：知识库范围为空 → 直接返回空结果，不发起任何统计 SQL")
    void emptyScopeShouldShortCircuit() {
        login(MANAGER_ID, "ROLE_KB_MANAGER", true);
        when(kbMembershipService.listAccessibleKbIds(MANAGER_ID)).thenReturn(List.of());

        RagQualityOverviewVO overview = service.overview(range(LocalDateTime.now().minusDays(1), LocalDateTime.now()));
        assertThat(overview.getTotalCount()).isZero();
        assertThat(overview.getLikeRate()).isNull();
        assertThat(service.trend(range(LocalDateTime.now().minusDays(1), LocalDateTime.now()))).isEmpty();
        assertThat(service.kbStat(range(LocalDateTime.now().minusDays(1), LocalDateTime.now()))).isEmpty();

        verify(statMapper, never()).selectOverview(any(), any(), any());
        verify(statMapper, never()).selectTrendByDay(any(), any(), any());
        verify(statMapper, never()).selectKbStat(any(), any(), any());
    }

    @Test
    @DisplayName("TC-Q13：知识库维度每行点赞率单独计算，名称缺失时兜底")
    void kbStatShouldFillLikeRateAndName() {
        when(statMapper.selectKbStat(any(), any(), any())).thenReturn(List.of(
                RagQualityKbStatVO.builder().kbId(7L).kbName("制度库").totalCount(10)
                        .likeCount(3).dislikeCount(1).build(),
                RagQualityKbStatVO.builder().kbId(8L).kbName(null).totalCount(4)
                        .likeCount(0).dislikeCount(0).build()));

        List<RagQualityKbStatVO> rows = service.kbStat(range(LocalDateTime.now().minusDays(1), LocalDateTime.now()));

        assertThat(rows.get(0).getLikeRate()).isEqualTo(0.75D);
        assertThat(rows.get(1).getLikeRate()).as("无反馈 → null").isNull();
        assertThat(rows.get(1).getKbName()).isEqualTo("知识库 8");
    }

    // ==================================================================
    // 埋点
    // ==================================================================

    @Test
    @DisplayName("TC-Q14：成功/失败埋点；统计 SQL 异常时埋点失败且异常向上抛")
    void metricsShouldRecordSuccessAndFailure() {
        when(statMapper.selectOverview(any(), any(), any())).thenReturn(new RagQualityOverviewVO());
        service.overview(range(LocalDateTime.now().minusDays(1), LocalDateTime.now()));
        assertThat(counterValue(RagMetricsConstant.STATUS_SUCCESS)).isEqualTo(1.0D);

        when(statMapper.selectTrendByDay(any(), any(), any()))
                .thenThrow(new IllegalStateException("db down"));
        assertThatThrownBy(() -> service.trend(range(LocalDateTime.now().minusDays(1), LocalDateTime.now())))
                .isInstanceOf(IllegalStateException.class);
        assertThat(counterValue(RagMetricsConstant.STATUS_FAIL)).isEqualTo(1.0D);
    }

    // ==================================================================
    // 测试辅助
    // ==================================================================

    /**
     * 构造时间范围查询。
     *
     * @param start 起始
     * @param end   结束
     * @return 查询条件
     */
    private RagQualityStatQuery range(LocalDateTime start, LocalDateTime end) {
        RagQualityStatQuery query = new RagQualityStatQuery();
        query.setStartTime(start);
        query.setEndTime(end);
        return query;
    }

    /**
     * 构造登录上下文。
     *
     * @param userId   用户ID
     * @param roleCode 角色
     * @param hasPerm  是否拥有 rag:quality:view
     */
    private void login(long userId, String roleCode, boolean hasPerm) {
        Set<String> perms = hasPerm ? Set.of(RagQualityStatService.PERM_QUALITY_VIEW) : Set.of();
        LoginUser loginUser = new LoginUser(userId, "user" + userId, null, "测试用户", 1, Set.of(roleCode), perms);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(loginUser, null, loginUser.getAuthorities()));
    }

    /**
     * 取看板查询指标计数。
     *
     * @param status 状态
     * @return 计数
     */
    private double counterValue(String status) {
        Counter counter = registry.find(RagMetricsConstant.METRIC_QUALITY_QUERY_TOTAL)
                .tag(RagMetricsConstant.TAG_STATUS, status)
                .counter();
        return counter == null ? 0D : counter.count();
    }
}
