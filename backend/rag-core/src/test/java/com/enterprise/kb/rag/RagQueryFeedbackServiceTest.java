package com.enterprise.kb.rag;

import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.security.LoginUser;
import com.enterprise.kb.rag.dto.RagQueryFeedbackDetailResponse;
import com.enterprise.kb.rag.dto.RagQueryFeedbackQuery;
import com.enterprise.kb.rag.dto.RagQueryFeedbackResponse;
import com.enterprise.kb.rag.dto.RagQueryFeedbackSubmitRequest;
import com.enterprise.kb.rag.entity.KbRagQueryFeedback;
import com.enterprise.kb.rag.entity.KbRagQueryHistory;
import com.enterprise.kb.rag.mapper.KbRagQueryFeedbackMapper;
import com.enterprise.kb.rag.mapper.KbRagQueryHistoryMapper;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.service.RagQueryFeedbackService;
import com.enterprise.kb.rag.service.RagQueryHistoryService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P3-09】检索结果反馈服务单元测试。
 *
 * <p>覆盖需求指定的五类：<b>重复提交拦截</b>、<b>用户越权校验</b>、<b>更新覆盖</b>、
 * <b>评语长度截断</b>、<b>唯一约束校验</b>；另覆盖枚举校验、管理员分页权限与详情读取权限。</p>
 *
 * <p><b>为什么用真实的 {@link RagQueryHistoryService}</b>：归属校验是反馈提交的越权防线，
 * 用 mock 把它 stub 掉等于没测；这里注入真实的 P3-08 服务 + mock 的 Mapper，
 * 让"历史属于谁"由 Mapper 返回值驱动，从而真正验证越权路径。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-09：检索结果反馈服务")
@org.junit.jupiter.api.Tag("unit")
class RagQueryFeedbackServiceTest {

    private static final long USER_ID = 9101L;

    private static final long OTHER_USER_ID = 9102L;

    private static final long ADMIN_ID = 9103L;

    private static final long HISTORY_ID = 5101L;

    private static final long FEEDBACK_ID = 6101L;

    private final KbRagQueryFeedbackMapper feedbackMapper = mock(KbRagQueryFeedbackMapper.class);

    private final KbRagQueryHistoryMapper historyMapper = mock(KbRagQueryHistoryMapper.class);

    private final ObjectMapper objectMapper = new ObjectMapper();

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private final RagRetrievalMetrics metrics = new RagRetrievalMetrics(registry);

    private ThreadPoolTaskExecutor executor;

    private RagQueryFeedbackService service;

    @BeforeEach
    void setUp() {
        executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(4);
        executor.setThreadNamePrefix("feedback-test-");
        executor.initialize();
        RagQueryHistoryService historyService =
                new RagQueryHistoryService(historyMapper, metrics, objectMapper, executor, feedbackMapper);
        service = new RagQueryFeedbackService(feedbackMapper, historyService, metrics, objectMapper);
        login(USER_ID, "ROLE_KB_VIEWER");
        // 默认：检索历史属于当前用户
        when(historyMapper.selectById(HISTORY_ID)).thenReturn(history(HISTORY_ID, USER_ID));
    }

    @AfterEach
    void tearDown() {
        executor.shutdown();
        SecurityContextHolder.clearContext();
    }

    // ==================================================================
    // 提交 / 更新
    // ==================================================================

    @Test
    @DisplayName("TC-F1：首次提交点赞 —— 落库字段完整，成功指标 type=like/status=success")
    void firstSubmitShouldInsert() {
        when(feedbackMapper.selectByUserAndHistory(USER_ID, HISTORY_ID)).thenReturn(null);

        RagQueryFeedbackResponse response = service.submit(request("like", null));

        ArgumentCaptor<KbRagQueryFeedback> captor = ArgumentCaptor.forClass(KbRagQueryFeedback.class);
        verify(feedbackMapper).insert(captor.capture());
        KbRagQueryFeedback saved = captor.getValue();
        assertThat(saved.getQueryHistoryId()).isEqualTo(HISTORY_ID);
        assertThat(saved.getUserId()).isEqualTo(USER_ID);
        assertThat(saved.getFeedbackType()).isEqualTo("like");
        assertThat(saved.getFeedbackComment()).isNull();
        assertThat(saved.getCreateTime()).isNotNull();
        assertThat(saved.getUpdateTime()).isNotNull();
        assertThat(response.getFeedbackType()).isEqualTo("like");
        assertThat(response.getQueryHistoryId()).isEqualTo(HISTORY_ID);
        assertThat(counterValue("like", RagMetricsConstant.STATUS_SUCCESS)).isEqualTo(1.0D);
    }

    @Test
    @DisplayName("TC-F2：重复提交被拦截为更新 —— 不再 insert，切换类型并写入评语")
    void repeatedSubmitShouldUpdateInsteadOfInsert() {
        KbRagQueryFeedback existing = feedback(FEEDBACK_ID, "like", null);
        when(feedbackMapper.selectByUserAndHistory(USER_ID, HISTORY_ID)).thenReturn(existing);
        when(feedbackMapper.updateFeedback(eq(FEEDBACK_ID), eq(USER_ID), anyString(), any(), any()))
                .thenReturn(1);

        RagQueryFeedbackResponse response = service.submit(request("dislike", "召回内容与问题无关"));

        verify(feedbackMapper, never()).insert(any(KbRagQueryFeedback.class));
        verify(feedbackMapper).updateFeedback(eq(FEEDBACK_ID), eq(USER_ID), eq("dislike"),
                eq("召回内容与问题无关"), any(LocalDateTime.class));
        assertThat(response.getId()).isEqualTo(FEEDBACK_ID);
        assertThat(response.getFeedbackType()).isEqualTo("dislike");
        assertThat(response.getFeedbackComment()).isEqualTo("召回内容与问题无关");
        assertThat(counterValue("dislike", RagMetricsConstant.STATUS_SUCCESS)).isEqualTo(1.0D);
    }

    @Test
    @DisplayName("TC-F3：唯一约束兜底 —— 并发下 insert 撞唯一索引时回落为更新，不抛异常")
    void duplicateKeyShouldFallBackToUpdate() {
        when(feedbackMapper.selectByUserAndHistory(USER_ID, HISTORY_ID))
                .thenReturn(null)                      // 先查：没有
                .thenReturn(feedback(FEEDBACK_ID, "like", null));   // 冲突后重查：已被并发写入
        when(feedbackMapper.insert(any(KbRagQueryFeedback.class)))
                .thenThrow(new DuplicateKeyException("idx_user_history"));
        when(feedbackMapper.updateFeedback(eq(FEEDBACK_ID), eq(USER_ID), anyString(), any(), any()))
                .thenReturn(1);

        RagQueryFeedbackResponse response = service.submit(request("like", "并发兜底"));

        verify(feedbackMapper).insert(any(KbRagQueryFeedback.class));
        verify(feedbackMapper).updateFeedback(eq(FEEDBACK_ID), eq(USER_ID), eq("like"), eq("并发兜底"),
                any(LocalDateTime.class));
        assertThat(response.getId()).isEqualTo(FEEDBACK_ID);
        // 一条检索历史 + 一个用户最终只有一条记录（同一个 id 被更新）
        assertThat(counterValue("like", RagMetricsConstant.STATUS_SUCCESS)).isEqualTo(1.0D);
    }

    @Test
    @DisplayName("TC-F4：评语超长截断到列宽（500 字符含省略号）")
    void oversizedCommentShouldBeTruncated() {
        when(feedbackMapper.selectByUserAndHistory(USER_ID, HISTORY_ID)).thenReturn(null);

        service.submit(request("dislike", "错".repeat(800)));

        ArgumentCaptor<KbRagQueryFeedback> captor = ArgumentCaptor.forClass(KbRagQueryFeedback.class);
        verify(feedbackMapper).insert(captor.capture());
        String comment = captor.getValue().getFeedbackComment();
        assertThat(comment).hasSize(RagQueryFeedbackService.COMMENT_MAX);
        assertThat(comment).endsWith("…");
    }

    @Test
    @DisplayName("TC-F5：空白评语按 NULL 入库（不存空串）")
    void blankCommentShouldBeStoredAsNull() {
        when(feedbackMapper.selectByUserAndHistory(USER_ID, HISTORY_ID)).thenReturn(null);

        service.submit(request("like", "   "));

        ArgumentCaptor<KbRagQueryFeedback> captor = ArgumentCaptor.forClass(KbRagQueryFeedback.class);
        verify(feedbackMapper).insert(captor.capture());
        assertThat(captor.getValue().getFeedbackComment()).isNull();
    }

    // ==================================================================
    // 越权与枚举校验
    // ==================================================================

    @Test
    @DisplayName("TC-F6：越权 —— 对他人的检索历史提交反馈返回 30020，且不触达反馈表")
    void submitToOthersHistoryShouldBeRejected() {
        when(historyMapper.selectById(HISTORY_ID)).thenReturn(history(HISTORY_ID, OTHER_USER_ID));

        assertThatThrownBy(() -> service.submit(request("like", null)))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.RAG_HISTORY_NOT_FOUND.getCode());
        verify(feedbackMapper, never()).insert(any(KbRagQueryFeedback.class));
        verify(feedbackMapper, never()).updateFeedback(anyLong(), anyLong(), anyString(), any(), any());
        assertThat(counterValue("like", RagMetricsConstant.STATUS_FAIL)).isEqualTo(1.0D);
    }

    @Test
    @DisplayName("TC-F7：检索历史不存在同样 30020（不区分'不存在'与'是别人的'）")
    void submitToMissingHistoryShouldBeRejected() {
        when(historyMapper.selectById(HISTORY_ID)).thenReturn(null);

        assertThatThrownBy(() -> service.submit(request("like", null)))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.RAG_HISTORY_NOT_FOUND.getCode());
    }

    @Test
    @DisplayName("TC-F8：反馈类型枚举校验 —— 非法类型/为空一律 10001")
    void invalidFeedbackTypeShouldBeRejected() {
        assertThatThrownBy(() -> service.submit(request("hate", null)))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.PARAM_ERROR.getCode());

        assertThatThrownBy(() -> service.submit(request(null, null)))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.PARAM_ERROR.getCode());
        verify(feedbackMapper, never()).insert(any(KbRagQueryFeedback.class));
    }

    @Test
    @DisplayName("TC-F9：类型大小写与空白归一化（LIKE → like）")
    void feedbackTypeShouldBeNormalized() {
        when(feedbackMapper.selectByUserAndHistory(USER_ID, HISTORY_ID)).thenReturn(null);

        RagQueryFeedbackResponse response = service.submit(request("  LIKE  ", null));

        assertThat(response.getFeedbackType()).isEqualTo("like");
    }

    // ==================================================================
    // 管理端分页
    // ==================================================================

    @Test
    @DisplayName("TC-F10：管理端分页仅管理员可用 —— 普通用户 20002 且不查询数据")
    void pageShouldRejectNormalUser() {
        login(USER_ID, "ROLE_KB_VIEWER");

        assertThatThrownBy(() -> service.page(new RagQueryFeedbackQuery()))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.FORBIDDEN.getCode());
        verify(feedbackMapper, never()).countFeedbacks(any(), any(), any());
    }

    @Test
    @DisplayName("TC-F11：管理员分页按时间与类型筛选，无数据时不再查列表")
    void pageShouldReturnRecordsForAdmin() {
        login(ADMIN_ID, "ROLE_ADMIN");
        RagQueryFeedbackQuery query = new RagQueryFeedbackQuery();
        query.setFeedbackType("DISLIKE");
        when(feedbackMapper.countFeedbacks(any(), any(), eq("dislike"))).thenReturn(1L);
        RagQueryFeedbackResponse row = RagQueryFeedbackResponse.builder()
                .id(FEEDBACK_ID).queryHistoryId(HISTORY_ID).userId(USER_ID)
                .feedbackType("dislike").feedbackComment("不相关").queryText("年假有几天").build();
        when(feedbackMapper.pageFeedbacks(any(), any(), eq("dislike"), anyLong(), anyLong()))
                .thenReturn(List.of(row));

        PageResult<RagQueryFeedbackResponse> page = service.page(query);

        assertThat(page.getTotal()).isEqualTo(1L);
        assertThat(page.getRecords()).hasSize(1);
        assertThat(page.getRecords().get(0).getQueryText()).isEqualTo("年假有几天");
        assertThat(page.getRecords().get(0).isHistoryAvailable()).isTrue();
    }

    @Test
    @DisplayName("TC-F12：分页参数与时间范围校验（非法值 10001）")
    void pageShouldValidateParameters() {
        login(ADMIN_ID, "ROLE_ADMIN");

        RagQueryFeedbackQuery reversed = new RagQueryFeedbackQuery();
        reversed.setStartTime(LocalDateTime.now());
        reversed.setEndTime(LocalDateTime.now().minusDays(1));
        assertThatThrownBy(() -> service.page(reversed))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.PARAM_ERROR.getCode());

        RagQueryFeedbackQuery badPage = new RagQueryFeedbackQuery();
        badPage.setCurrent(0L);
        assertThatThrownBy(() -> service.page(badPage))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.PARAM_ERROR.getCode());

        RagQueryFeedbackQuery badType = new RagQueryFeedbackQuery();
        badType.setFeedbackType("hate");
        assertThatThrownBy(() -> service.page(badType))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.PARAM_ERROR.getCode());

        RagQueryFeedbackQuery oversized = new RagQueryFeedbackQuery();
        oversized.setSize(RagQueryFeedbackService.PAGE_SIZE_MAX + 1);
        assertThatThrownBy(() -> service.page(oversized))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.PARAM_ERROR.getCode());
    }

    // ==================================================================
    // 详情与回显
    // ==================================================================

    @Test
    @DisplayName("TC-F13：本人反馈回显走 P3-08 的关联查询（带归属校验）")
    void myFeedbackShouldDelegateWithOwnershipCheck() {
        RagQueryFeedbackResponse own = RagQueryFeedbackResponse.builder()
                .id(FEEDBACK_ID).queryHistoryId(HISTORY_ID).userId(USER_ID)
                .feedbackType("like").queryText("年假有几天").build();
        when(feedbackMapper.selectResponseByUserAndHistory(USER_ID, HISTORY_ID)).thenReturn(own);

        RagQueryFeedbackResponse response = service.myFeedback(HISTORY_ID);

        assertThat(response).isNotNull();
        assertThat(response.getFeedbackType()).isEqualTo("like");
        verify(feedbackMapper, times(1)).selectResponseByUserAndHistory(USER_ID, HISTORY_ID);

        // 越权：不是自己的历史 → 30020
        when(historyMapper.selectById(HISTORY_ID)).thenReturn(history(HISTORY_ID, OTHER_USER_ID));
        assertThatThrownBy(() -> service.myFeedback(HISTORY_ID))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.RAG_HISTORY_NOT_FOUND.getCode());
    }

    @Test
    @DisplayName("TC-F14：详情读取 —— 本人可读；他人记录仅管理员可读（返回该记录归属人的反馈）")
    void historyDetailShouldRespectOwnerOrAdmin() {
        KbRagQueryHistory ownHistory = history(HISTORY_ID, USER_ID);
        when(historyMapper.selectById(HISTORY_ID)).thenReturn(ownHistory);
        when(feedbackMapper.selectResponseByUserAndHistory(USER_ID, HISTORY_ID)).thenReturn(null);

        RagQueryFeedbackDetailResponse detail = service.historyDetail(HISTORY_ID);
        assertThat(detail.getHistory()).isNotNull();
        assertThat(detail.getHistory().getId()).isEqualTo(HISTORY_ID);
        assertThat(detail.getFeedback()).isNull();

        // 他人的记录 + 普通用户 → 30020
        when(historyMapper.selectById(HISTORY_ID)).thenReturn(history(HISTORY_ID, OTHER_USER_ID));
        assertThatThrownBy(() -> service.historyDetail(HISTORY_ID))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.RAG_HISTORY_NOT_FOUND.getCode());

        // 他人的记录 + 管理员 → 允许，并带出"该记录归属人"的反馈
        login(ADMIN_ID, "ROLE_ADMIN");
        RagQueryFeedbackResponse others = RagQueryFeedbackResponse.builder()
                .id(FEEDBACK_ID).queryHistoryId(HISTORY_ID).userId(OTHER_USER_ID)
                .feedbackType("dislike").feedbackComment("召回不相关").build();
        when(feedbackMapper.selectResponseByUserAndHistory(OTHER_USER_ID, HISTORY_ID)).thenReturn(others);
        RagQueryFeedbackDetailResponse adminView = service.historyDetail(HISTORY_ID);
        assertThat(adminView.getFeedback()).isNotNull();
        assertThat(adminView.getFeedback().getUserId()).isEqualTo(OTHER_USER_ID);
    }

    @Test
    @DisplayName("TC-F15：未登录一律 20001")
    void anonymousShouldBeRejected() {
        SecurityContextHolder.clearContext();
        assertThatThrownBy(() -> service.submit(request("like", null)))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.UNAUTHORIZED.getCode());
        assertThatThrownBy(() -> service.page(new RagQueryFeedbackQuery()))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.UNAUTHORIZED.getCode());
    }

    // ==================================================================
    // 测试辅助
    // ==================================================================

    /**
     * 构造提交入参。
     *
     * @param type    反馈类型
     * @param comment 评语
     * @return 入参
     */
    private RagQueryFeedbackSubmitRequest request(String type, String comment) {
        RagQueryFeedbackSubmitRequest request = new RagQueryFeedbackSubmitRequest();
        request.setQueryHistoryId(HISTORY_ID);
        request.setFeedbackType(type);
        request.setFeedbackComment(comment);
        return request;
    }

    /**
     * 构造检索历史实体。
     *
     * @param id     历史ID
     * @param userId 归属用户
     * @return 实体
     */
    private KbRagQueryHistory history(long id, long userId) {
        KbRagQueryHistory history = new KbRagQueryHistory();
        history.setId(id);
        history.setUserId(userId);
        history.setKbIds("[9992]");
        history.setQueryText("年假有几天");
        history.setTopK(5);
        history.setSearchMode("single");
        history.setElapsedMs(120L);
        history.setStatus("success");
        history.setChunkCount(2);
        history.setChunkSummary("chunkId=1,docId=2,kbId=9992,score=0.9");
        history.setCreateTime(LocalDateTime.now());
        return history;
    }

    /**
     * 构造反馈实体（模拟已存在的记录）。
     *
     * @param id      反馈ID
     * @param type    类型
     * @param comment 评语
     * @return 实体
     */
    private KbRagQueryFeedback feedback(long id, String type, String comment) {
        KbRagQueryFeedback entity = new KbRagQueryFeedback();
        entity.setId(id);
        entity.setQueryHistoryId(HISTORY_ID);
        entity.setUserId(USER_ID);
        entity.setFeedbackType(type);
        entity.setFeedbackComment(comment);
        entity.setCreateTime(LocalDateTime.now().minusMinutes(5));
        entity.setUpdateTime(LocalDateTime.now().minusMinutes(5));
        return entity;
    }

    /**
     * 构造登录上下文。
     *
     * @param userId   用户ID
     * @param roleCode 角色
     */
    private void login(long userId, String roleCode) {
        LoginUser loginUser = new LoginUser(userId, "user" + userId, null, "测试用户", 1,
                Set.of(roleCode), Set.of());
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(loginUser, null, loginUser.getAuthorities()));
    }

    /**
     * 取反馈提交指标计数。
     *
     * @param type   类型
     * @param status 状态
     * @return 计数
     */
    private double counterValue(String type, String status) {
        Counter counter = registry.find(RagMetricsConstant.METRIC_FEEDBACK_SUBMIT_TOTAL)
                .tag(RagMetricsConstant.TAG_TYPE, type)
                .tag(RagMetricsConstant.TAG_STATUS, status)
                .counter();
        return counter == null ? 0D : counter.count();
    }
}
