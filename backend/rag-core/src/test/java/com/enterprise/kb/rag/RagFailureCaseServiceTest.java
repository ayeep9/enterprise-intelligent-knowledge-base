package com.enterprise.kb.rag;

import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.security.LoginUser;
import com.enterprise.kb.knowledgebase.service.KbMembershipService;
import com.enterprise.kb.rag.dto.RagFailureCaseExportRowVO;
import com.enterprise.kb.rag.dto.RagFailureCaseQuery;
import com.enterprise.kb.rag.dto.RagFailureCaseVO;
import com.enterprise.kb.rag.label.RagLabelFilter;
import com.enterprise.kb.rag.mapper.RagFailureCaseMapper;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.service.RagFailureCaseService;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P3-11】失败案例挖掘服务单元测试。
 *
 * <p>覆盖需求指定的五类：<b>时间范围拦截（>90 天）</b>、<b>导出条数上限保护</b>、
 * <b>知识库管理员数据权限过滤</b>、<b>多条件组合筛选</b>、<b>参数校验（结束早于开始）</b>；
 * 另覆盖权限校验、关键词转义、分页参数、知识库名称裁剪与 CSV 脱敏/转义。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-11：失败案例挖掘服务")
@org.junit.jupiter.api.Tag("unit")
class RagFailureCaseServiceTest {

    private static final long ADMIN_ID = 9301L;

    private static final long MANAGER_ID = 9302L;

    private final RagFailureCaseMapper caseMapper = mock(RagFailureCaseMapper.class);

    private final KbMembershipService kbMembershipService = mock(KbMembershipService.class);

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private final RagRetrievalMetrics metrics = new RagRetrievalMetrics(registry);

    private RagFailureCaseService service;

    @BeforeEach
    void setUp() {
        service = new RagFailureCaseService(caseMapper, kbMembershipService, metrics, new ObjectMapper());
        login(ADMIN_ID, "ROLE_ADMIN", true);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    // ==================================================================
    // 权限
    // ==================================================================

    @Test
    @DisplayName("TC-F1：无 rag:quality:view 权限 → 20002，且不发起任何查询")
    void shouldRejectWithoutPermission() {
        login(MANAGER_ID, "ROLE_KB_MANAGER", false);

        assertThatThrownBy(() -> service.page(new RagFailureCaseQuery()))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.FORBIDDEN.getCode());
        verify(caseMapper, never()).countCases(any(), any(), any(), any(), any(), any(), any(), any());
        verify(caseMapper, never()).selectExportRows(any(), any(), any(), any(), any(), any(), any(), any(), anyLong());
        assertThat(counterValue(RagMetricsConstant.QUERY_TYPE_PAGE, RagMetricsConstant.STATUS_FAIL))
                .isEqualTo(1.0D);
    }

    @Test
    @DisplayName("TC-F2：未登录 → 20001")
    void anonymousShouldBeRejected() {
        SecurityContextHolder.clearContext();
        assertThatThrownBy(() -> service.exportCsv(null))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.UNAUTHORIZED.getCode());
    }

    // ==================================================================
    // 时间范围保护
    // ==================================================================

    @Test
    @DisplayName("TC-F3：时间范围超过 90 天 → 10001，且不发起查询")
    void shouldRejectRangeOverNinetyDays() {
        RagFailureCaseQuery query = range(LocalDateTime.now().minusDays(91), LocalDateTime.now());

        assertThatThrownBy(() -> service.page(query))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.PARAM_ERROR.getCode());
        verify(caseMapper, never()).countCases(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("TC-F4：恰好 90 天（含首尾）放行；91 天拦截")
    void shouldAllowExactlyNinetyDays() {
        LocalDateTime end = LocalDateTime.now();
        RagFailureCaseQuery ok = range(end.minusDays(89), end);
        when(caseMapper.countCases(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(0L);

        assertThat(service.page(ok).getTotal()).isZero();
        verify(caseMapper).countCases(eq(ok.getStartTime()), eq(ok.getEndTime()), isNull(), isNull(),
                isNull(), isNull(), isNull(), argThat(RagLabelFilter::isEmpty));

        RagFailureCaseQuery over = range(end.minusDays(90), end);
        assertThatThrownBy(() -> service.page(over))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.PARAM_ERROR.getCode());
    }

    @Test
    @DisplayName("TC-F5：结束时间早于开始时间 → 10001")
    void shouldRejectReversedRange() {
        RagFailureCaseQuery query = range(LocalDateTime.now(), LocalDateTime.now().minusDays(1));
        assertThatThrownBy(() -> service.exportCsv(query))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.PARAM_ERROR.getCode());
    }

    @Test
    @DisplayName("TC-F6：不传时间范围默认最近 7 天（含今天）")
    void shouldDefaultToLastSevenDays() {
        when(caseMapper.countCases(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(0L);

        service.page(new RagFailureCaseQuery());

        ArgumentCaptor<LocalDateTime> start = ArgumentCaptor.forClass(LocalDateTime.class);
        ArgumentCaptor<LocalDateTime> end = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(caseMapper).countCases(start.capture(), end.capture(), any(), any(), any(), any(), any(), argThat(RagLabelFilter::isEmpty));
        assertThat(java.time.temporal.ChronoUnit.DAYS.between(start.getValue(), end.getValue())).isEqualTo(6L);
    }

    // ==================================================================
    // 多条件组合筛选
    // ==================================================================

    @Test
    @DisplayName("TC-F7：多条件组合（状态 + 反馈类型 + 关键词 + 知识库）全部下推到 SQL")
    void combinedFiltersShouldBePushedDown() {
        RagFailureCaseQuery query = range(LocalDateTime.now().minusDays(1), LocalDateTime.now());
        query.setStatus("FAIL");
        query.setFeedbackType("Dislike");
        query.setKeyword("  年假  ");
        query.setKbIds(List.of(7L, 7L, 8L));
        when(caseMapper.countCases(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1L);
        when(caseMapper.selectCases(any(), any(), any(), any(), any(), any(), any(), any(), anyLong(), anyLong()))
                .thenReturn(List.of(caseRow(1L, "[7,8]")));
        when(caseMapper.selectKbNames(any())).thenReturn(List.of(Map.of("kbId", 7L, "kbName", "制度库"),
                Map.of("kbId", 8L, "kbName", "技术库")));

        PageResult<RagFailureCaseVO> page = service.page(query);

        // 状态/反馈类型小写归一、关键词去空格并转义后加 %、知识库去重
        verify(caseMapper).countCases(eq(query.getStartTime()), eq(query.getEndTime()), eq("fail"),
                eq("dislike"), eq("%年假%"), eq("[7,8]"), isNull(), argThat(RagLabelFilter::isEmpty));
        assertThat(page.getTotal()).isEqualTo(1L);
        assertThat(page.getRecords().get(0).getKbNames()).containsExactly("制度库", "技术库");
    }

    @Test
    @DisplayName("TC-F8：关键词中的 LIKE 通配符被转义（% _ \\ ）")
    void keywordWildcardsShouldBeEscaped() {
        RagFailureCaseQuery query = range(LocalDateTime.now().minusDays(1), LocalDateTime.now());
        query.setKeyword("50%_a\\b");
        when(caseMapper.countCases(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(0L);

        service.page(query);

        ArgumentCaptor<String> pattern = ArgumentCaptor.forClass(String.class);
        verify(caseMapper).countCases(any(), any(), any(), any(), pattern.capture(), any(), any(), argThat(RagLabelFilter::isEmpty));
        assertThat(pattern.getValue()).isEqualTo("%50\\%\\_a\\\\b%");
    }

    @Test
    @DisplayName("TC-F9：非法状态/反馈类型/超长关键词/超量知识库 → 10001")
    void shouldValidateEnumsAndLimits() {
        LocalDateTime start = LocalDateTime.now().minusDays(1);
        LocalDateTime end = LocalDateTime.now();

        RagFailureCaseQuery badStatus = range(start, end);
        badStatus.setStatus("success");
        assertThatThrownBy(() -> service.page(badStatus))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.PARAM_ERROR.getCode());

        RagFailureCaseQuery badFeedback = range(start, end);
        badFeedback.setFeedbackType("hate");
        assertThatThrownBy(() -> service.page(badFeedback))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.PARAM_ERROR.getCode());

        RagFailureCaseQuery longKeyword = range(start, end);
        longKeyword.setKeyword("长".repeat(RagFailureCaseService.KEYWORD_MAX + 1));
        assertThatThrownBy(() -> service.page(longKeyword))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.PARAM_ERROR.getCode());

        RagFailureCaseQuery tooManyKbs = range(start, end);
        List<Long> kbIds = new ArrayList<>();
        for (long i = 1; i <= RagFailureCaseService.KB_IDS_MAX + 1; i++) {
            kbIds.add(i);
        }
        tooManyKbs.setKbIds(kbIds);
        assertThatThrownBy(() -> service.page(tooManyKbs))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.PARAM_ERROR.getCode());
    }

    @Test
    @DisplayName("TC-F10：分页参数校验（页码 <1、每页 >100 → 10001）")
    void shouldValidatePaging() {
        when(caseMapper.countCases(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(0L);

        RagFailureCaseQuery badPage = range(LocalDateTime.now().minusDays(1), LocalDateTime.now());
        badPage.setCurrent(0L);
        assertThatThrownBy(() -> service.page(badPage))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.PARAM_ERROR.getCode());

        RagFailureCaseQuery badSize = range(LocalDateTime.now().minusDays(1), LocalDateTime.now());
        badSize.setSize(RagFailureCaseService.PAGE_SIZE_MAX + 1);
        assertThatThrownBy(() -> service.page(badSize))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.PARAM_ERROR.getCode());
    }

    // ==================================================================
    // 数据权限
    // ==================================================================

    @Test
    @DisplayName("TC-F11：管理员全量（知识库条件为 null），不查成员关系")
    void adminShouldQueryAll() {
        when(caseMapper.countCases(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(0L);

        service.page(range(LocalDateTime.now().minusDays(1), LocalDateTime.now()));

        verify(caseMapper).countCases(any(), any(), any(), any(), any(), any(), isNull(), argThat(RagLabelFilter::isEmpty));
        verify(kbMembershipService, never()).listAccessibleKbIds(any());
    }

    @Test
    @DisplayName("TC-F12：知识库管理员下推可读范围（scope= [7]）")
    void managerShouldPushDownScope() {
        login(MANAGER_ID, "ROLE_KB_MANAGER", true);
        when(kbMembershipService.listAccessibleKbIds(MANAGER_ID)).thenReturn(List.of(7L));
        when(caseMapper.countCases(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(0L);

        service.page(range(LocalDateTime.now().minusDays(1), LocalDateTime.now()));

        verify(caseMapper).countCases(any(), any(), any(), any(), any(), any(), eq("[7]"), argThat(RagLabelFilter::isEmpty));
    }

    @Test
    @DisplayName("TC-F13：可读知识库范围为空 → 直接返回空结果，不发起任何 SQL")
    void emptyScopeShouldShortCircuit() {
        login(MANAGER_ID, "ROLE_KB_MANAGER", true);
        when(kbMembershipService.listAccessibleKbIds(MANAGER_ID)).thenReturn(List.of());
        LocalDateTime start = LocalDateTime.now().minusDays(1);
        LocalDateTime end = LocalDateTime.now();

        PageResult<RagFailureCaseVO> page = service.page(range(start, end));
        String csv = service.exportCsv(range(start, end));

        assertThat(page.getRecords()).isEmpty();
        assertThat(csv).startsWith("\uFEFF").contains("query,知识库名称");
        verify(caseMapper, never()).countCases(any(), any(), any(), any(), any(), any(), any(), any());
        verify(caseMapper, never()).selectExportRows(any(), any(), any(), any(), any(), any(), any(), any(), anyLong());
    }

    @Test
    @DisplayName("TC-F14：非管理员返回的知识库ID/名称按权限裁剪（不泄露无权知识库）")
    void kbFieldsShouldBeTrimmedByPermission() {
        login(MANAGER_ID, "ROLE_KB_MANAGER", true);
        when(kbMembershipService.listAccessibleKbIds(MANAGER_ID)).thenReturn(List.of(7L));
        when(caseMapper.countCases(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1L);
        // 该行同时命中 7（有权）与 9（无权）
        when(caseMapper.selectCases(any(), any(), any(), any(), any(), any(), any(), any(), anyLong(), anyLong()))
                .thenReturn(List.of(caseRow(1L, "[7,9]")));
        when(caseMapper.selectKbNames(any())).thenReturn(List.of(Map.of("kbId", 7L, "kbName", "制度库")));

        PageResult<RagFailureCaseVO> page = service.page(range(LocalDateTime.now().minusDays(1), LocalDateTime.now()));

        RagFailureCaseVO row = page.getRecords().get(0);
        assertThat(row.getKbIds()).as("无权知识库必须被裁掉").containsExactly(7L);
        assertThat(row.getKbNames()).containsExactly("制度库");
        // 只查有权知识库的名称
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Long>> captor = ArgumentCaptor.forClass(List.class);
        verify(caseMapper).selectKbNames(captor.capture());
        assertThat(captor.getValue()).containsExactly(7L);
    }

    // ==================================================================
    // 导出：上限保护 + 脱敏 + 转义
    // ==================================================================

    @Test
    @DisplayName("TC-F15：导出超过 1000 条 → 10001（明确报错而不是静默截断）")
    void exportShouldRejectOverLimit() {
        List<RagFailureCaseExportRowVO> rows = new ArrayList<>();
        for (int i = 0; i <= RagFailureCaseService.EXPORT_MAX; i++) {
            rows.add(exportRow("q" + i, "[7]"));
        }
        when(caseMapper.selectExportRows(any(), any(), any(), any(), any(), any(), any(), any(), anyLong()))
                .thenReturn(rows);

        assertThatThrownBy(() -> service.exportCsv(range(LocalDateTime.now().minusDays(1), LocalDateTime.now())))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.PARAM_ERROR.getCode());
        // 取数上限为 1000 + 1（多取一条用于判断超限）
        verify(caseMapper).selectExportRows(any(), any(), any(), any(), any(), any(), any(), any(),
                eq((long) RagFailureCaseService.EXPORT_MAX + 1));
        assertThat(counterValue(RagMetricsConstant.QUERY_TYPE_EXPORT, RagMetricsConstant.STATUS_FAIL))
                .isEqualTo(1.0D);
    }

    @Test
    @DisplayName("TC-F16：CSV 脱敏与转义 —— BOM、表头、字段引号转义、不含用户隐私与正文")
    void csvShouldBeMaskedAndEscaped() {
        RagFailureCaseExportRowVO row = RagFailureCaseExportRowVO.builder()
                .queryText("年假,有\"几天\"")
                .kbIdsJson("[7]")
                .status("fail")
                .feedbackType("dislike")
                .feedbackComment("召回\n内容与问题无关")
                .createTime(LocalDateTime.of(2026, 10, 15, 10, 30, 0))
                .chunkSummary("chunkId=1,docId=2,kbId=7,score=0.87")
                .build();
        when(caseMapper.selectExportRows(any(), any(), any(), any(), any(), any(), any(), any(), anyLong()))
                .thenReturn(List.of(row));
        when(caseMapper.selectKbNames(any())).thenReturn(List.of(Map.of("kbId", 7L, "kbName", "制度库")));

        String csv = service.exportCsv(range(LocalDateTime.now().minusDays(1), LocalDateTime.now()));

        assertThat(csv).startsWith("\uFEFF");
        assertThat(csv).contains("query,知识库名称,知识库ID,检索状态,标签,反馈类型,用户评语,检索时间,chunk摘要");
        // 含逗号/引号的字段被引号包裹且内部引号双写
        assertThat(csv).contains("\"年假,有\"\"几天\"\"\"");
        // 换行被替换为空格（保持一行一条记录）
        assertThat(csv).contains("召回 内容与问题无关");
        assertThat(csv).contains("制度库,7,fail,user_dislike,dislike");
        assertThat(csv).contains("2026-10-15 10:30:00");
        // 脱敏：不含用户ID、用户名、文档正文等
        assertThat(csv).doesNotContain("userId").doesNotContain("operator").doesNotContain("文档正文");
        assertThat(counterValue(RagMetricsConstant.QUERY_TYPE_EXPORT, RagMetricsConstant.STATUS_SUCCESS))
                .isEqualTo(1.0D);
    }

    @Test
    @DisplayName("TC-F17：分页成功埋点（page + success）")
    void pageShouldRecordSuccessMetric() {
        when(caseMapper.countCases(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(0L);

        service.page(range(LocalDateTime.now().minusDays(1), LocalDateTime.now()));

        assertThat(counterValue(RagMetricsConstant.QUERY_TYPE_PAGE, RagMetricsConstant.STATUS_SUCCESS))
                .isEqualTo(1.0D);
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
    private RagFailureCaseQuery range(LocalDateTime start, LocalDateTime end) {
        RagFailureCaseQuery query = new RagFailureCaseQuery();
        query.setStartTime(start);
        query.setEndTime(end);
        return query;
    }

    /**
     * 构造案例行。
     *
     * @param id        历史ID
     * @param kbIdsJson 命中知识库JSON
     * @return 行
     */
    private RagFailureCaseVO caseRow(long id, String kbIdsJson) {
        return RagFailureCaseVO.builder()
                .id(id)
                .queryText("年假有几天")
                .kbIdsJson(kbIdsJson)
                .status("fail")
                .feedbackType("dislike")
                .feedbackComment("召回不相关")
                .chunkCount(2)
                .chunkSummary("chunkId=1,docId=2,kbId=7,score=0.87")
                .createTime(LocalDateTime.now())
                .build();
    }

    /**
     * 构造导出行。
     *
     * @param query  query
     * @param kbJson 命中知识库JSON
     * @return 行
     */
    private RagFailureCaseExportRowVO exportRow(String query, String kbJson) {
        return RagFailureCaseExportRowVO.builder()
                .queryText(query)
                .kbIdsJson(kbJson)
                .status("fail")
                .createTime(LocalDateTime.now())
                .build();
    }

    /**
     * 构造登录上下文。
     *
     * @param userId   用户ID
     * @param roleCode 角色
     * @param hasPerm  是否拥有 rag:quality:view
     */
    private void login(long userId, String roleCode, boolean hasPerm) {
        Set<String> perms = hasPerm ? Set.of(RagFailureCaseService.PERM_QUALITY_VIEW) : Set.of();
        LoginUser loginUser = new LoginUser(userId, "user" + userId, null, "测试用户", 1, Set.of(roleCode), perms);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(loginUser, null, loginUser.getAuthorities()));
    }

    /**
     * 取失败案例查询指标计数。
     *
     * @param type   类型（page / export）
     * @param status 状态
     * @return 计数
     */
    private double counterValue(String type, String status) {
        Counter counter = registry.find(RagMetricsConstant.METRIC_FAILURE_CASE_QUERY_TOTAL)
                .tag(RagMetricsConstant.TAG_TYPE, type)
                .tag(RagMetricsConstant.TAG_STATUS, status)
                .counter();
        return counter == null ? 0D : counter.count();
    }
}
