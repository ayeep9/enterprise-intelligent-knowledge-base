package com.enterprise.kb.rag;

import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.security.LoginUser;
import com.enterprise.kb.knowledgebase.service.KbMembershipService;
import com.enterprise.kb.rag.dto.RagSlowQueryQuery;
import com.enterprise.kb.rag.dto.RagSlowQueryStatResponse;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.metrics.RagSlowQuerySample;
import com.enterprise.kb.rag.service.RagSlowQueryStatService;
import com.enterprise.kb.rag.trace.RagSlowQueryProperties;
import com.enterprise.kb.rag.trace.RagSlowThresholdStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.LocalDateTime;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P3-14】慢查询统计服务单元测试。
 *
 * <p>覆盖：权限、时间窗默认值与跨度保护、知识库数据权限、慢/缓存/知识库筛选、TopN 与 P95、
 * 阈值覆盖读写（不落库、只走 Redis）。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-14：慢查询统计服务")
@org.junit.jupiter.api.Tag("unit")
class RagSlowQueryStatServiceTest {

    private static final long ADMIN_ID = 9401L;

    private static final long VIEWER_ID = 9402L;

    private static final long KB_ID = 8101L;

    private static final long OTHER_KB_ID = 8102L;

    private final RagRetrievalMetrics metrics = mock(RagRetrievalMetrics.class);

    private final RagSlowThresholdStore thresholdStore = mock(RagSlowThresholdStore.class);

    private final KbMembershipService kbMembershipService = mock(KbMembershipService.class);

    private RagSlowQueryProperties properties;

    private RagSlowQueryStatService service;

    @BeforeEach
    void setUp() {
        properties = new RagSlowQueryProperties();
        properties.setEnabled(true);
        properties.setThresholdMs(1000L);
        properties.setTopN(10);
        service = new RagSlowQueryStatService(metrics, thresholdStore, properties, kbMembershipService);
        when(metrics.recentSlowQuerySamples()).thenReturn(List.of());
        when(metrics.slowWindow()).thenReturn(new RagRetrievalMetrics.SlowWindowSnapshot(300L, 0L, 0L, 0L, 0L,
                0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L));
        login(ADMIN_ID, "ROLE_ADMIN", true);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("TC-SQ1：缺少 monitor:view → 20002，且不读取任何采样")
    void shouldRejectWithoutPermission() {
        login(VIEWER_ID, "ROLE_USER", false);

        assertThatThrownBy(() -> service.stat(new RagSlowQueryQuery()))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getCode()).isEqualTo(20002));
        verify(metrics, never()).recentSlowQuerySamples();
    }

    @Test
    @DisplayName("TC-SQ2：未指定时间范围 → 默认回溯 300 秒，retentionSamples 取环形缓冲容量")
    void shouldUseDefaultWindow() {
        RagSlowQueryStatResponse response = service.stat(new RagSlowQueryQuery());

        assertThat(response.getStartTime()).isNotNull();
        assertThat(response.getEndTime()).isNotNull();
        assertThat(java.time.Duration.between(response.getStartTime(), response.getEndTime()).getSeconds())
                .isEqualTo(RagSlowQueryStatService.DEFAULT_LOOKBACK_SECONDS);
        assertThat(response.getRetentionSamples()).isEqualTo(RagRetrievalMetrics.SLOW_SAMPLE_CAPACITY);
        assertThat(response.getDefaultThresholdMs()).isEqualTo(1000L);
    }

    @Test
    @DisplayName("TC-SQ3：slowOnly=true 只保留慢查询，并算慢查询占比与 P95")
    void shouldFilterSlowOnly() {
        when(metrics.recentSlowQuerySamples()).thenReturn(List.of(
                sample(KB_ID, 200L, false, RagMetricsConstant.CACHE_HIT, 20L),
                sample(KB_ID, 1500L, true, RagMetricsConstant.CACHE_MISS, 900L),
                sample(KB_ID, 3000L, true, RagMetricsConstant.CACHE_MISS, 1200L)));

        RagSlowQueryQuery query = new RagSlowQueryQuery();
        query.setSlowOnly(true);
        RagSlowQueryStatResponse response = service.stat(query);

        assertThat(response.getTotalSamples()).isEqualTo(2);
        assertThat(response.getSlowCount()).isEqualTo(2);
        assertThat(response.getSlowRate()).isEqualTo(1.0D);
        assertThat(response.getMaxElapsedMs()).isEqualTo(3000L);
        assertThat(response.getAvgElapsedMs()).isEqualTo(2250.0D);
        assertThat(response.getP95ElapsedMs()).isEqualTo(3000.0D);
        assertThat(response.getTopSlow()).hasSize(2);
        assertThat(response.getTopSlow().get(0).getElapsedMs()).isEqualTo(3000L);
    }

    @Test
    @DisplayName("TC-SQ4：cacheHit 过滤命中/未命中/跳过各自独立")
    void shouldFilterByCacheHit() {
        when(metrics.recentSlowQuerySamples()).thenReturn(List.of(
                sample(KB_ID, 200L, false, RagMetricsConstant.CACHE_HIT, 20L),
                sample(KB_ID, 300L, false, RagMetricsConstant.CACHE_MISS, 30L),
                sample(KB_ID, 400L, false, RagMetricsConstant.CACHE_SKIP, 40L)));

        RagSlowQueryQuery query = new RagSlowQueryQuery();
        query.setCacheHit(RagMetricsConstant.CACHE_MISS);
        assertThat(service.stat(query).getTotalSamples()).isEqualTo(1);

        query.setCacheHit("bogus");
        assertThat(service.stat(query).getTotalSamples()).isEqualTo(3);
    }

    @Test
    @DisplayName("TC-SQ5：按知识库筛选，越权库直接 403")
    void shouldFilterByKbAndRejectForeignKb() {
        when(metrics.recentSlowQuerySamples()).thenReturn(List.of(
                sample(KB_ID, 200L, false, RagMetricsConstant.CACHE_HIT, 20L),
                sample(OTHER_KB_ID, 210L, false, RagMetricsConstant.CACHE_HIT, 21L)));

        RagSlowQueryQuery query = new RagSlowQueryQuery();
        query.setKbId(KB_ID);
        assertThat(service.stat(query).getTotalSamples()).isEqualTo(1);

        login(VIEWER_ID, "ROLE_USER", true);
        when(kbMembershipService.listAccessibleKbIds(VIEWER_ID)).thenReturn(List.of(KB_ID));
        assertThat(service.stat(query).getTotalSamples()).isEqualTo(1);

        RagSlowQueryQuery other = new RagSlowQueryQuery();
        other.setKbId(OTHER_KB_ID);
        assertThatThrownBy(() -> service.stat(other))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getCode()).isEqualTo(20002));
    }

    @Test
    @DisplayName("TC-SQ6：时间倒置或跨度超过 24 小时 → 10001")
    void shouldRejectInvalidRange() {
        RagSlowQueryQuery reversed = new RagSlowQueryQuery();
        reversed.setStartTime(LocalDateTime.now());
        reversed.setEndTime(LocalDateTime.now().minusHours(1));
        assertThatThrownBy(() -> service.stat(reversed))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getCode()).isEqualTo(10001));

        RagSlowQueryQuery tooWide = new RagSlowQueryQuery();
        tooWide.setStartTime(LocalDateTime.now().minusDays(2));
        tooWide.setEndTime(LocalDateTime.now());
        assertThatThrownBy(() -> service.stat(tooWide))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getCode()).isEqualTo(10001));
    }

    @Test
    @DisplayName("TC-SQ7：TopN 受上限约束（1~50），默认取配置值")
    void shouldClampTopN() {
        RagSlowQueryQuery query = new RagSlowQueryQuery();
        query.setTopN(0);
        assertThat(service.stat(query).getTopN()).isEqualTo(1);

        query.setTopN(999);
        assertThat(service.stat(query).getTopN()).isEqualTo(RagSlowQueryStatService.TOP_N_MAX);
    }

    @Test
    @DisplayName("TC-SQ8：窗口快照字段透传到 window* 系列，不影响筛选口径")
    void shouldMergeWindowSnapshot() {
        when(metrics.slowWindow()).thenReturn(new RagRetrievalMetrics.SlowWindowSnapshot(300L, 20L, 4000L, 900L,
                1000L, 500L, 100L, 4L, 3600L, 1200L, 20L, 300L, 200L, 50L, 4000L, 1200L));

        RagSlowQueryStatResponse response = service.stat(new RagSlowQueryQuery());

        assertThat(response.getWindowRetrievalCount()).isEqualTo(20L);
        assertThat(response.getWindowSlowCount()).isEqualTo(4L);
        assertThat(response.getWindowSlowRate()).isEqualTo(0.2D);
        assertThat(response.getWindowSlowMaxMs()).isEqualTo(1200L);
        assertThat(response.getWindowAvgElapsedMs()).isEqualTo(200.0D);
        assertThat(response.getTotalSamples()).isZero();
    }

    @Test
    @DisplayName("TC-SQ9：阈值覆盖写入校验（非法值 10001），合法值只写 Redis store")
    void shouldValidateAndSaveThreshold() {
        assertThatThrownBy(() -> service.saveThreshold(KB_ID, 0L))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getCode()).isEqualTo(10001));

        assertThat(service.saveThreshold(KB_ID, 800L)).isEqualTo(800L);
        verify(thresholdStore).save(KB_ID, 800L);

        service.removeThreshold(KB_ID);
        verify(thresholdStore).remove(KB_ID);
    }

    @Test
    @DisplayName("TC-SQ10：生效阈值 = 单库覆盖优先，回落到全局默认")
    void shouldResolveEffectiveThreshold() {
        when(thresholdStore.get(KB_ID)).thenReturn(OptionalLong.of(500L));
        when(thresholdStore.get(eq(OTHER_KB_ID))).thenReturn(OptionalLong.empty());

        assertThat(service.effectiveThreshold(KB_ID)).isEqualTo(500L);
        assertThat(service.effectiveThreshold(OTHER_KB_ID)).isEqualTo(1000L);
        assertThat(service.overrideThreshold(KB_ID)).hasValue(500L);
        assertThat(service.overrideThreshold(OTHER_KB_ID)).isEmpty();
    }

    @Test
    @DisplayName("TC-SQ11：采样按时间窗裁剪（窗外样本不参与统计）")
    void shouldFilterByTimeRange() {
        LocalDateTime now = LocalDateTime.now();
        RagSlowQuerySample inWindow = sample(KB_ID, 200L, false, RagMetricsConstant.CACHE_HIT, 20L);
        RagSlowQuerySample old = RagSlowQuerySample.builder()
                .timestamp(System.currentTimeMillis() - 3_600_000L)
                .traceId("old")
                .queryText("历史")
                .kbIds(List.of(KB_ID))
                .kbTag(String.valueOf(KB_ID))
                .elapsedMs(9999L)
                .cacheResult(RagMetricsConstant.CACHE_MISS)
                .slow(true)
                .build();
        when(metrics.recentSlowQuerySamples()).thenReturn(List.of(old, inWindow));

        RagSlowQueryQuery query = new RagSlowQueryQuery();
        query.setStartTime(now.minusMinutes(1));
        query.setEndTime(now.plusMinutes(1));
        RagSlowQueryStatResponse response = service.stat(query);

        assertThat(response.getTotalSamples()).isEqualTo(1);
        assertThat(response.getMaxElapsedMs()).isEqualTo(200L);
    }

    /**
     * 构造一条采样。
     *
     * @param kbId      知识库ID
     * @param elapsedMs 总耗时
     * @param slow      是否慢查询
     * @param cacheHit  缓存结果
     * @param vectorMs  向量耗时
     * @return 采样
     */
    private RagSlowQuerySample sample(long kbId, long elapsedMs, boolean slow, String cacheHit, long vectorMs) {
        return RagSlowQuerySample.builder()
                .timestamp(System.currentTimeMillis())
                .traceId("trace-" + elapsedMs)
                .queryText("查询" + elapsedMs)
                .kbId(kbId)
                .kbTag(String.valueOf(kbId))
                .kbIds(List.of(kbId))
                .elapsedMs(elapsedMs)
                .cacheResult(cacheHit)
                .rerankEnabled(true)
                .rewriteEnabled(false)
                .slow(slow)
                .rewriteMs(5L)
                .cacheMs(2L)
                .vectorMs(vectorMs)
                .permissionMs(3L)
                .rerankMs(7L)
                .truncateMs(1L)
                .status(RagMetricsConstant.STATUS_SUCCESS)
                .build();
    }

    /**
     * 模拟登录。
     *
     * @param userId   用户ID
     * @param roleCode 角色
     * @param hasPerm  是否拥有 monitor:view
     */
    private void login(long userId, String roleCode, boolean hasPerm) {
        Set<String> perms = hasPerm ? Set.of(RagSlowQueryStatService.PERM_MONITOR_VIEW) : Set.of();
        LoginUser loginUser = new LoginUser(userId, "user" + userId, null, "测试用户", 1, Set.of(roleCode), perms);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(loginUser, null, loginUser.getAuthorities()));
    }
}
