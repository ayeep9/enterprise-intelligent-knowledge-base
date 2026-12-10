package com.enterprise.kb.rag;

import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.security.LoginUser;
import com.enterprise.kb.knowledgebase.service.KbMembershipService;
import com.enterprise.kb.rag.dto.RagCaseLabelVO;
import com.enterprise.kb.rag.dto.RagFailureCaseExportRowVO;
import com.enterprise.kb.rag.dto.RagFailureCaseQuery;
import com.enterprise.kb.rag.dto.RagFailureCaseVO;
import com.enterprise.kb.rag.label.RagCaseLabel;
import com.enterprise.kb.rag.label.RagLabelFilter;
import com.enterprise.kb.rag.mapper.RagFailureCaseMapper;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.service.RagFailureCaseService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P3-12】失败案例"标签"相关的服务层单元测试。
 *
 * <p>与 {@link RagFailureCaseServiceTest} 分工：那边测 P3-11 的时间窗/导出上限/权限裁剪，
 * 这里专测标签<b>三件事</b>：</p>
 * <ol>
 *     <li><b>入参校验</b>：未知编码与超量勾选必须显式报错（静默忽略会让人误以为"筛过了"）；</li>
 *     <li><b>下推 Mapper</b>：选中的标签要正确拆成"JSON 条件 + 点踩条件"两部分；</li>
 *     <li><b>读时合成</b>：返回行的标签 = 落库标签 ∪ 点踩派生标签，顺序稳定、去重。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-12：失败案例标签（服务层）")
@org.junit.jupiter.api.Tag("unit")
class RagCaseLabelServiceTest {

    private static final long ADMIN_ID = 9401L;

    private final RagFailureCaseMapper caseMapper = mock(RagFailureCaseMapper.class);

    private final KbMembershipService kbMembershipService = mock(KbMembershipService.class);

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private RagFailureCaseService service;

    @BeforeEach
    void setUp() {
        service = new RagFailureCaseService(caseMapper, kbMembershipService,
                new RagRetrievalMetrics(registry), new ObjectMapper());
        login(ADMIN_ID, true);
        when(caseMapper.selectKbNames(any())).thenReturn(List.of(Map.of("kbId", 7L, "kbName", "制度库")));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    // ==================================================================
    // 标签字典
    // ==================================================================

    @Test
    @DisplayName("TC-LS1：字典返回 5 个标签，顺序与枚举一致，只有 user_dislike 标记为派生")
    void dictionaryShouldExposeAllLabels() {
        List<RagCaseLabelVO> dictionary = service.labelDictionary();

        assertThat(dictionary).hasSize(RagCaseLabel.values().length);
        assertThat(dictionary).extracting(RagCaseLabelVO::getCode)
                .containsExactlyElementsOf(RagCaseLabel.allCodes());
        assertThat(dictionary).filteredOn(RagCaseLabelVO::getDerived)
                .extracting(RagCaseLabelVO::getCode)
                .containsExactly("user_dislike");
        assertThat(dictionary).allSatisfy(item -> {
            assertThat(item.getLabel()).isNotBlank();
            assertThat(item.getDescription()).isNotBlank();
        });
    }

    @Test
    @DisplayName("TC-LS2：无 rag:quality:view 权限 → 字典接口 20002")
    void dictionaryShouldRequirePermission() {
        login(ADMIN_ID, false);

        assertThatThrownBy(() -> service.labelDictionary())
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.FORBIDDEN.getCode());
    }

    // ==================================================================
    // 入参校验
    // ==================================================================

    @Test
    @DisplayName("TC-LS3：不支持的标签编码 → 10001，且不发起任何查询")
    void shouldRejectUnknownLabel() {
        RagFailureCaseQuery query = range();
        query.setLabels(List.of("no_such_label"));

        assertThatThrownBy(() -> service.page(query))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("不支持的标签")
                .hasMessageContaining("no_such_label");
        verify(caseMapper, never()).countCases(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("TC-LS4：标签超过 5 个 → 10001")
    void shouldRejectTooManyLabels() {
        RagFailureCaseQuery query = range();
        query.setLabels(List.of("no_chunk_retrieved", "rerank_all_filtered", "query_too_long",
                "kb_permission_deny", "user_dislike", "no_chunk_retrieved"));

        assertThatThrownBy(() -> service.page(query))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("最多");
    }

    @Test
    @DisplayName("TC-LS5：空串/空白标签被忽略（前端 clearable 清空会传空串）")
    void shouldIgnoreBlankLabels() {
        when(caseMapper.countCases(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(0L);
        RagFailureCaseQuery query = range();
        query.setLabels(List.of("", "   "));

        service.page(query);

        ArgumentCaptor<RagLabelFilter> captor = ArgumentCaptor.forClass(RagLabelFilter.class);
        verify(caseMapper).countCases(any(), any(), any(), any(), any(), any(), any(), captor.capture());
        assertThat(captor.getValue().isEmpty()).as("全空 → 等价不限标签").isTrue();
    }

    // ==================================================================
    // 下推 Mapper
    // ==================================================================

    @Test
    @DisplayName("TC-LS6：选落库标签 → labelFilter 只带 JSON 条件，不带点踩条件")
    void shouldPushStoredLabelsToMapper() {
        when(caseMapper.countCases(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(0L);
        RagFailureCaseQuery query = range();
        query.setLabels(List.of("no_chunk_retrieved"));

        service.page(query);

        ArgumentCaptor<RagLabelFilter> captor = ArgumentCaptor.forClass(RagLabelFilter.class);
        verify(caseMapper).countCases(any(), any(), any(), any(), any(), any(), any(), captor.capture());
        RagLabelFilter filter = captor.getValue();
        assertThat(filter.getLabelsJson()).isEqualTo("[\"no_chunk_retrieved\"]");
        assertThat(filter.isIncludeDislike()).isFalse();
    }

    @Test
    @DisplayName("TC-LS7：选点踩 → labelFilter 走反馈条件；分页与导出都带同一份标签条件")
    void shouldPushDislikeToMapperForPageAndExport() {
        when(caseMapper.countCases(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1L);
        when(caseMapper.selectCases(any(), any(), any(), any(), any(), any(), any(), any(), anyLong(), anyLong()))
                .thenReturn(List.of());
        when(caseMapper.selectExportRows(any(), any(), any(), any(), any(), any(), any(), any(), anyLong()))
                .thenReturn(List.of());
        RagFailureCaseQuery query = range();
        query.setLabels(List.of("user_dislike"));

        service.page(query);
        service.exportCsv(query);

        ArgumentCaptor<RagLabelFilter> countCaptor = ArgumentCaptor.forClass(RagLabelFilter.class);
        verify(caseMapper).countCases(any(), any(), any(), any(), any(), any(), any(), countCaptor.capture());
        assertThat(countCaptor.getValue().isIncludeDislike()).isTrue();
        assertThat(countCaptor.getValue().getLabelsJson()).isNull();

        ArgumentCaptor<RagLabelFilter> exportCaptor = ArgumentCaptor.forClass(RagLabelFilter.class);
        verify(caseMapper).selectExportRows(any(), any(), any(), any(), any(), any(), any(),
                exportCaptor.capture(), anyLong());
        assertThat(exportCaptor.getValue().isIncludeDislike())
                .as("导出必须与分页同一套标签口径").isTrue();
    }

    // ==================================================================
    // 读时合成标签
    // ==================================================================

    @Test
    @DisplayName("TC-LS8：落库标签 + 点踩派生 → 行标签按枚举顺序合并，且不含重复")
    void shouldMergeStoredAndDerivedLabels() {
        when(caseMapper.countCases(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1L);
        when(caseMapper.selectCases(any(), any(), any(), any(), any(), any(), any(), any(), anyLong(), anyLong()))
                .thenReturn(List.of(row("{\"case_labels\":[\"query_too_long\"]}", "dislike")));

        PageResult<RagFailureCaseVO> page = service.page(range());

        assertThat(page.getRecords()).hasSize(1);
        assertThat(page.getRecords().get(0).getLabels())
                .containsExactly("query_too_long", "user_dislike");
        assertThat(page.getRecords().get(0).getExtraJson()).as("extraJson 不对外输出").isNotNull();
    }

    @Test
    @DisplayName("TC-LS9：无落库标签且非点踩 → 空列表（前端显示 -）")
    void shouldReturnEmptyLabelsWhenNothingMatches() {
        when(caseMapper.countCases(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1L);
        when(caseMapper.selectCases(any(), any(), any(), any(), any(), any(), any(), any(), anyLong(), anyLong()))
                .thenReturn(List.of(row(null, null)));

        assertThat(service.page(range()).getRecords().get(0).getLabels()).isEmpty();
    }

    @Test
    @DisplayName("TC-LS10：脏 extra_json 不影响列表返回（降级为空标签而不是整页报错）")
    void shouldNotFailPageOnDirtyExtraJson() {
        when(caseMapper.countCases(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1L);
        when(caseMapper.selectCases(any(), any(), any(), any(), any(), any(), any(), any(), anyLong(), anyLong()))
                .thenReturn(List.of(row("{broken", null)));

        PageResult<RagFailureCaseVO> page = service.page(range());

        assertThat(page.getRecords()).hasSize(1);
        assertThat(page.getRecords().get(0).getLabels()).isEmpty();
    }

    // ==================================================================
    // 导出标签列
    // ==================================================================

    @Test
    @DisplayName("TC-LS11：CSV 标签列输出英文编码，多标签用 | 分隔（可对齐筛选参数）")
    void csvShouldContainLabelColumn() {
        when(caseMapper.selectExportRows(any(), any(), any(), any(), any(), any(), any(), any(), anyLong()))
                .thenReturn(List.of(RagFailureCaseExportRowVO.builder()
                        .queryText("年假有几天")
                        .kbIdsJson("[7]")
                        .status("fail")
                        .extraJson("{\"case_labels\":[\"no_chunk_retrieved\"]}")
                        .feedbackType("dislike")
                        .createTime(LocalDateTime.of(2026, 10, 15, 10, 30, 0))
                        .build()));

        String csv = service.exportCsv(range());

        assertThat(csv).contains("检索状态,标签,反馈类型");
        assertThat(csv).contains("fail,no_chunk_retrieved | user_dislike,dislike");
    }

    @Test
    @DisplayName("TC-LS12：导出同样受未知标签拦截（避免导出全量被当作\"筛选结果\"）")
    void exportShouldRejectUnknownLabel() {
        RagFailureCaseQuery query = range();
        query.setLabels(List.of("bad_code"));

        assertThatThrownBy(() -> service.exportCsv(query))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("不支持的标签");
        verify(caseMapper, never()).selectExportRows(any(), any(), any(), any(), any(), any(), any(), any(), anyLong());
        verify(caseMapper, times(0)).countCases(any(), any(), any(), any(), any(), any(), any(), any());
    }

    // ==================================================================
    // 测试辅助
    // ==================================================================

    /**
     * 构造近 7 天查询条件。
     *
     * @return 查询条件
     */
    private RagFailureCaseQuery range() {
        RagFailureCaseQuery query = new RagFailureCaseQuery();
        query.setStartTime(LocalDateTime.now().minusDays(1));
        query.setEndTime(LocalDateTime.now());
        return query;
    }

    /**
     * 构造案例行。
     *
     * @param extraJson    扩展字段（可空）
     * @param feedbackType 反馈类型（可空）
     * @return 行
     */
    private RagFailureCaseVO row(String extraJson, String feedbackType) {
        return RagFailureCaseVO.builder()
                .id(1L)
                .queryText("年假有几天")
                .kbIdsJson("[7]")
                .status("fail")
                .extraJson(extraJson)
                .feedbackType(feedbackType)
                .chunkCount(0)
                .createTime(LocalDateTime.now())
                .build();
    }

    /**
     * 构造登录上下文。
     *
     * @param userId  用户ID
     * @param hasPerm 是否拥有 rag:quality:view
     */
    private void login(long userId, boolean hasPerm) {
        Set<String> perms = hasPerm ? Set.of(RagFailureCaseService.PERM_QUALITY_VIEW) : Set.of();
        LoginUser loginUser = new LoginUser(userId, "user" + userId, null, "测试用户", 1,
                Set.of("ROLE_ADMIN"), perms);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(loginUser, null, loginUser.getAuthorities()));
    }
}
