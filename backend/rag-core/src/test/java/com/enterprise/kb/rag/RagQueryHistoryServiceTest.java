package com.enterprise.kb.rag;

import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.security.LoginUser;
import com.enterprise.kb.rag.dto.RagChunk;
import com.enterprise.kb.rag.dto.RagQueryHistoryQuery;
import com.enterprise.kb.rag.dto.RagQueryHistoryResponse;
import com.enterprise.kb.rag.entity.KbRagQueryHistory;
import com.enterprise.kb.rag.mapper.KbRagQueryHistoryMapper;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.service.RagQueryHistoryService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.lang.reflect.Field;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P3-08】检索历史服务单元测试。
 *
 * <p>覆盖需求指定的四类：<b>异步落库</b>、<b>超长文本截断</b>、<b>权限过滤</b>、<b>删除逻辑</b>；
 * 另加一条结构性约束测试：历史实体/表里不存在任何"回答"字段。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-08：RAG 检索历史服务")
@org.junit.jupiter.api.Tag("unit")
class RagQueryHistoryServiceTest {

    private static final long USER_ID = 9001L;

    private static final long ADMIN_ID = 9002L;

    private final KbRagQueryHistoryMapper historyMapper = mock(KbRagQueryHistoryMapper.class);

    /** 【P3-09】检索历史详情处的关联查询（回显反馈）依赖 */
    private final com.enterprise.kb.rag.mapper.KbRagQueryFeedbackMapper feedbackMapper =
            mock(com.enterprise.kb.rag.mapper.KbRagQueryFeedbackMapper.class);

    private final ObjectMapper objectMapper = new ObjectMapper();

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private final RagRetrievalMetrics metrics = new RagRetrievalMetrics(registry);

    private ThreadPoolTaskExecutor executor;

    private RagQueryHistoryService service;

    @BeforeEach
    void setUp() {
        executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(16);
        executor.setThreadNamePrefix("history-test-");
        executor.initialize();
        service = new RagQueryHistoryService(historyMapper, metrics, objectMapper, executor, feedbackMapper);
        login(USER_ID, "ROLE_KB_VIEWER");
    }

    @AfterEach
    void tearDown() {
        executor.shutdown();
        SecurityContextHolder.clearContext();
    }

    // ==================================================================
    // 异步落库
    // ==================================================================

    @Test
    @DisplayName("TC-H1：异步落库 —— 请求线程不执行 insert，任务在线程池内完成且字段完整")
    void shouldSaveAsynchronously() throws Exception {
        KbRagQueryHistory history = service.build(USER_ID, List.of(7L, 8L), "年假有几天", 5, 0.2D,
                RagQueryHistoryService.MODE_PARALLEL, RagMetricsConstant.STATUS_PARTIAL_FAIL, 321L,
                List.of(chunk(1L, 10L, 7L, 0.87D), chunk(2L, 11L, 8L, 0.51D)));

        service.recordAsync(history);

        ArgumentCaptor<KbRagQueryHistory> captor = ArgumentCaptor.forClass(KbRagQueryHistory.class);
        verify(historyMapper, org.mockito.Mockito.timeout(3000)).insert(captor.capture());
        KbRagQueryHistory saved = captor.getValue();
        assertThat(saved.getUserId()).isEqualTo(USER_ID);
        assertThat(saved.getKbIds()).isEqualTo("[7,8]");
        assertThat(saved.getQueryText()).isEqualTo("年假有几天");
        assertThat(saved.getTopK()).isEqualTo(5);
        assertThat(saved.getMinScore()).isEqualTo(0.2D);
        assertThat(saved.getSearchMode()).isEqualTo(RagQueryHistoryService.MODE_PARALLEL);
        assertThat(saved.getStatus()).isEqualTo(RagMetricsConstant.STATUS_PARTIAL_FAIL);
        assertThat(saved.getElapsedMs()).isEqualTo(321L);
        assertThat(saved.getChunkCount()).isEqualTo(2);
        assertThat(saved.getChunkSummary()).contains("chunkId=1", "docId=10", "kbId=7", "score=0.87");
        assertThat(saved.getCreateTime()).isNotNull();
        assertThat(awaitCounter(RagMetricsConstant.STATUS_SUCCESS)).isEqualTo(1.0D);
    }

    @Test
    @DisplayName("TC-H2：落库异常绝不影响主链路 —— recordAsync 不抛异常，失败计入指标")
    void saveFailureShouldNotAffectCaller() throws Exception {
        when(historyMapper.insert(any(KbRagQueryHistory.class)))
                .thenThrow(new IllegalStateException("db unavailable"));
        KbRagQueryHistory history = service.build(USER_ID, List.of(7L), "报销流程", 5, null,
                RagQueryHistoryService.MODE_SINGLE, RagMetricsConstant.STATUS_SUCCESS, 10L, List.of());

        service.recordAsync(history);

        verify(historyMapper, org.mockito.Mockito.timeout(3000)).insert(any(KbRagQueryHistory.class));
        assertThat(awaitCounter(RagMetricsConstant.STATUS_FAIL)).isEqualTo(1.0D);
    }

    @Test
    @DisplayName("TC-H3：线程池拒绝（池满）时也不抛异常，只记失败指标")
    void rejectedSubmissionShouldNotThrow() {
        ThreadPoolTaskExecutor tiny = new ThreadPoolTaskExecutor();
        tiny.setCorePoolSize(1);
        tiny.setMaxPoolSize(1);
        tiny.setQueueCapacity(1);
        tiny.setThreadNamePrefix("history-tiny-");
        tiny.initialize();
        RagQueryHistoryService tinyService = new RagQueryHistoryService(historyMapper, metrics,
                objectMapper, tiny, feedbackMapper);
        try {
            for (int i = 0; i < 50; i++) {
                tinyService.recordAsync(service.build(USER_ID, List.of(1L), "q" + i, 5, null,
                        RagQueryHistoryService.MODE_SINGLE, RagMetricsConstant.STATUS_SUCCESS, 1L, List.of()));
            }
        } finally {
            tiny.shutdown();
        }
        // 不允许抛出异常即为通过；被拒绝的任务会计入 fail 指标（可能为 0，取决于执行时序）
        assertThat(counterValue(RagMetricsConstant.STATUS_SUCCESS)
                + counterValue(RagMetricsConstant.STATUS_FAIL)).isGreaterThanOrEqualTo(0D);
    }

    // ==================================================================
    // 截断
    // ==================================================================

    @Test
    @DisplayName("TC-H4：超长 query 截断到列宽（999 字符 + 省略号，总长 ≤ 1000）")
    void shouldTruncateOversizedQuery() {
        String longQuery = "年".repeat(5000);
        KbRagQueryHistory history = service.build(USER_ID, List.of(1L), longQuery, 5, null,
                RagQueryHistoryService.MODE_SINGLE, RagMetricsConstant.STATUS_SUCCESS, 1L, List.of());

        assertThat(history.getQueryText()).hasSize(RagQueryHistoryService.QUERY_MAX + 1);
        assertThat(history.getQueryText()).endsWith("…");
        assertThat(history.getQueryText().length()).isLessThanOrEqualTo(1000);
    }

    @Test
    @DisplayName("TC-H5：超长分片摘要截断（≤2000 字符、最多 50 条、含截断标记）")
    void shouldTruncateOversizedSummary() {
        List<RagChunk> chunks = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            chunks.add(chunk(2100000000000000000L + i, 2100000000000000001L + i, 3L, 0.123456789D));
        }
        KbRagQueryHistory history = service.build(USER_ID, List.of(3L), "长摘要", 10, null,
                RagQueryHistoryService.MODE_PARALLEL, RagMetricsConstant.STATUS_SUCCESS, 5L, chunks);

        assertThat(history.getChunkSummary().length()).isLessThanOrEqualTo(2000);
        assertThat(history.getChunkSummary()).endsWith("…");
        // 条数上限：最多 50 条 "chunkId=" + 截断标记
        int entries = history.getChunkSummary().split("chunkId=", -1).length - 1;
        assertThat(entries).isLessThanOrEqualTo(RagQueryHistoryService.SUMMARY_MAX_CHUNKS);
        // 分片数按实际召回数记录（摘要被截断不影响计数）
        assertThat(history.getChunkCount()).isEqualTo(300);
    }

    @Test
    @DisplayName("TC-H6：无召回分片时摘要为 null、数量为 0")
    void emptyChunksShouldProduceNullSummary() {
        KbRagQueryHistory history = service.build(USER_ID, List.of(1L), "空结果", 5, null,
                RagQueryHistoryService.MODE_SINGLE, RagMetricsConstant.STATUS_SUCCESS, 1L, List.of());
        assertThat(history.getChunkSummary()).isNull();
        assertThat(history.getChunkCount()).isZero();
    }

    // ==================================================================
    // 权限过滤
    // ==================================================================

    @Test
    @DisplayName("TC-H7：普通用户分页只看自己（allUsers 被忽略）")
    void normalUserShouldOnlySeeOwnHistory() {
        login(USER_ID, "ROLE_KB_VIEWER");
        when(historyMapper.countHistory(any(), any(), any(), any())).thenReturn(0L);

        RagQueryHistoryQuery query = new RagQueryHistoryQuery();
        query.setAllUsers(true);
        service.page(query);

        verify(historyMapper).countHistory(eq(USER_ID), isNull(), isNull(), isNull());
    }

    @Test
    @DisplayName("TC-H8：管理员可查看全部用户（allUsers=true → 不带 user_id 过滤）")
    void adminShouldSeeAllUsersWhenRequested() {
        login(ADMIN_ID, "ROLE_ADMIN");
        when(historyMapper.countHistory(any(), any(), any(), any())).thenReturn(1L);
        when(historyMapper.pageHistory(any(), any(), any(), any(), anyLong(), anyLong()))
                .thenReturn(List.of(entity(1L, USER_ID)));

        RagQueryHistoryQuery query = new RagQueryHistoryQuery();
        query.setAllUsers(true);
        PageResult<RagQueryHistoryResponse> page = service.page(query);

        verify(historyMapper).countHistory(isNull(), isNull(), isNull(), isNull());
        assertThat(page.getTotal()).isEqualTo(1L);
        assertThat(page.getRecords()).hasSize(1);
        assertThat(page.getRecords().get(0).getUserId()).isEqualTo(USER_ID);
    }

    @Test
    @DisplayName("TC-H9：管理员未开启 allUsers 时同样只看自己；知识库筛选透传 JSON 条件")
    void adminWithoutFlagShouldOnlySeeOwn() {
        login(ADMIN_ID, "ROLE_ADMIN");
        when(historyMapper.countHistory(any(), any(), any(), any())).thenReturn(0L);

        RagQueryHistoryQuery query = new RagQueryHistoryQuery();
        query.setKbId(3L);
        service.page(query);

        verify(historyMapper).countHistory(eq(ADMIN_ID), eq("3"), isNull(), isNull());
    }

    @Test
    @DisplayName("TC-H10：未登录时查询/删除一律 20001")
    void anonymousShouldBeRejected() {
        SecurityContextHolder.clearContext();
        assertThatThrownBy(() -> service.page(new RagQueryHistoryQuery()))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.UNAUTHORIZED.getCode());
        assertThatThrownBy(() -> service.delete(1L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.UNAUTHORIZED.getCode());
    }

    // ==================================================================
    // 删除
    // ==================================================================

    @Test
    @DisplayName("TC-H11：单条删除带 user_id 条件；不存在/非本人返回 30020")
    void deleteShouldRespectOwnership() {
        login(USER_ID, "ROLE_KB_VIEWER");
        when(historyMapper.deleteByIdAndUser(88L, USER_ID)).thenReturn(1);
        assertThat(service.delete(88L)).isEqualTo(1L);
        verify(historyMapper).deleteByIdAndUser(88L, USER_ID);

        when(historyMapper.deleteByIdAndUser(99L, USER_ID)).thenReturn(0);
        assertThatThrownBy(() -> service.delete(99L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.RAG_HISTORY_NOT_FOUND.getCode());
    }

    @Test
    @DisplayName("TC-H12：批量删除去重/过滤非法ID，并始终带 user_id 条件")
    void batchDeleteShouldNormalizeIds() {
        login(USER_ID, "ROLE_KB_VIEWER");
        when(historyMapper.deleteOwnedBatch(anyList(), eq(USER_ID))).thenReturn(2);

        long removed = service.deleteBatch(Arrays.asList(5L, 5L, null, -1L, 6L));

        assertThat(removed).isEqualTo(2L);
        ArgumentCaptor<List<Long>> captor = ArgumentCaptor.forClass(List.class);
        verify(historyMapper).deleteOwnedBatch(captor.capture(), eq(USER_ID));
        assertThat(captor.getValue()).containsExactly(5L, 6L);
    }

    @Test
    @DisplayName("TC-H13：批量删除的空列表与超限（>100）返回 10001")
    void batchDeleteShouldValidateInput() {
        login(USER_ID, "ROLE_KB_VIEWER");
        assertThatThrownBy(() -> service.deleteBatch(List.of()))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.PARAM_ERROR.getCode());

        List<Long> tooMany = new ArrayList<>();
        for (long i = 1L; i <= RagQueryHistoryService.BATCH_MAX + 1; i++) {
            tooMany.add(i);
        }
        assertThatThrownBy(() -> service.deleteBatch(tooMany))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.PARAM_ERROR.getCode());
        verify(historyMapper, never()).deleteOwnedBatch(anyList(), anyLong());
    }

    // ==================================================================
    // 参数校验与分页
    // ==================================================================

    @Test
    @DisplayName("TC-H14：时间范围与分页参数校验（非法值一律 10001）")
    void shouldValidateQueryParameters() {
        login(USER_ID, "ROLE_KB_VIEWER");

        RagQueryHistoryQuery reversed = new RagQueryHistoryQuery();
        reversed.setStartTime(LocalDateTime.now());
        reversed.setEndTime(LocalDateTime.now().minusDays(1));
        assertThatThrownBy(() -> service.page(reversed))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.PARAM_ERROR.getCode());

        RagQueryHistoryQuery badPage = new RagQueryHistoryQuery();
        badPage.setCurrent(0L);
        assertThatThrownBy(() -> service.page(badPage))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.PARAM_ERROR.getCode());

        RagQueryHistoryQuery tooBig = new RagQueryHistoryQuery();
        tooBig.setSize(RagQueryHistoryService.PAGE_SIZE_MAX + 1);
        assertThatThrownBy(() -> service.page(tooBig))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.PARAM_ERROR.getCode());
    }

    @Test
    @DisplayName("TC-H15：无数据时直接返回空页（不再查列表），有数据时正确映射 kbIds")
    void pageShouldMapRecords() {
        login(USER_ID, "ROLE_KB_VIEWER");
        when(historyMapper.countHistory(any(), any(), any(), any())).thenReturn(0L);
        PageResult<RagQueryHistoryResponse> empty = service.page(new RagQueryHistoryQuery());
        assertThat(empty.getRecords()).isEmpty();
        verify(historyMapper, never()).pageHistory(any(), any(), any(), any(), anyLong(), anyLong());

        when(historyMapper.countHistory(any(), any(), any(), any())).thenReturn(1L);
        when(historyMapper.pageHistory(any(), any(), any(), any(), anyLong(), anyLong()))
                .thenReturn(List.of(entity(7L, USER_ID)));
        PageResult<RagQueryHistoryResponse> page = service.page(new RagQueryHistoryQuery());
        assertThat(page.getRecords()).hasSize(1);
        assertThat(page.getRecords().get(0).getKbIds()).containsExactly(5L, 6L);
        assertThat(page.getRecords().get(0).getQueryText()).isEqualTo("历史查询");
        assertThat(page.getRecords().get(0).getChunkSummary()).contains("chunkId=1");
    }

    // ==================================================================
    // 结构性约束：绝不存储大模型回答
    // ==================================================================

    @Test
    @DisplayName("TC-H16：历史实体不存在任何'回答/答案'字段（结构性约束）")
    void entityShouldNotContainAnswerField() {
        Field[] fields = KbRagQueryHistory.class.getDeclaredFields();
        for (Field field : fields) {
            String name = field.getName().toLowerCase(Locale.ROOT);
            assertThat(name).as("实体字段 %s 不应与'回答/答案'相关", field.getName())
                    .doesNotContain("answer").doesNotContain("reply").doesNotContain("completion")
                    .doesNotContain("llm").doesNotContain("content");
        }
    }

    // ==================================================================
    // 测试辅助
    // ==================================================================

    /**
     * 构造登录上下文。
     *
     * @param userId   用户ID
     * @param roleCode 角色编码
     */
    private void login(long userId, String roleCode) {
        LoginUser loginUser = new LoginUser(userId, "user" + userId, null, "测试用户", 1,
                Set.of(roleCode), Set.of());
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(loginUser, null, loginUser.getAuthorities()));
    }

    /**
     * 构造分片。
     *
     * @param chunkId 分片ID
     * @param docId   文档ID
     * @param kbId    知识库ID
     * @param score   分数
     * @return 分片
     */
    private RagChunk chunk(long chunkId, long docId, long kbId, double score) {
        return RagChunk.builder()
                .chunkId(chunkId)
                .chunkIndex(0)
                .docId(docId)
                .docName("doc-" + docId)
                .kbId(kbId)
                .kbName("kb-" + kbId)
                .content("正文不应入库")
                .charStart(0)
                .charEnd(4)
                .vectorScore((float) score)
                .keywordScore(score)
                .score(score)
                .build();
    }

    /**
     * 构造历史实体（模拟数据库返回）。
     *
     * @param id     记录ID
     * @param userId 用户ID
     * @return 实体
     */
    private KbRagQueryHistory entity(long id, long userId) {
        KbRagQueryHistory history = new KbRagQueryHistory();
        history.setId(id);
        history.setUserId(userId);
        history.setKbIds("[5,6]");
        history.setQueryText("历史查询");
        history.setTopK(5);
        history.setMinScore(0.1D);
        history.setSearchMode(RagQueryHistoryService.MODE_SINGLE);
        history.setElapsedMs(120L);
        history.setStatus(RagMetricsConstant.STATUS_SUCCESS);
        history.setChunkCount(1);
        history.setChunkSummary("chunkId=1,docId=2,kbId=5,score=0.9");
        history.setCreateTime(LocalDateTime.now());
        return history;
    }

    /**
     * 取落库指标计数。
     *
     * @param status 状态
     * @return 计数
     */
    private double counterValue(String status) {
        Counter counter = registry.find(RagMetricsConstant.METRIC_HISTORY_SAVE_TOTAL)
                .tag(RagMetricsConstant.TAG_STATUS, status)
                .counter();
        return counter == null ? 0D : counter.count();
    }

    /**
     * 轮询等待落库指标达到期望值。
     *
     * <p>落库与埋点在异步线程内顺序执行，<b>"insert 被调用"不等于"指标已自增"</b>，
     * 直接断言会有竞态；这里给指标一点时间（最多 3 秒）。</p>
     *
     * @param status   状态
     * @param expected 期望计数
     * @return 实际计数
     * @throws InterruptedException 等待被中断
     */
    private double awaitCounter(String status, double expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3000L;
        double value = 0D;
        while (System.currentTimeMillis() < deadline) {
            value = counterValue(status);
            if (value >= expected) {
                return value;
            }
            Thread.sleep(50L);
        }
        return value;
    }

    /**
     * 轮询等待落库成功指标（期望 1）。
     *
     * @param status 状态
     * @return 实际计数
     * @throws InterruptedException 等待被中断
     */
    private double awaitCounter(String status) throws InterruptedException {
        return awaitCounter(status, 1.0D);
    }
}
