package com.enterprise.kb.rag.service;

import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.security.LoginUser;
import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.infrastructure.async.AsyncConfig;
import com.enterprise.kb.rag.dto.RagChunk;
import com.enterprise.kb.rag.dto.RagQueryHistoryQuery;
import com.enterprise.kb.rag.dto.RagQueryHistoryResponse;
import com.enterprise.kb.rag.dto.RagQueryFeedbackResponse;
import com.enterprise.kb.rag.entity.KbRagQueryHistory;
import com.enterprise.kb.rag.history.RetrievalHistoryOutboxService;
import com.enterprise.kb.rag.label.RagCaseLabel;
import com.enterprise.kb.rag.label.RagCaseLabelCodec;
import com.enterprise.kb.rag.label.RagCaseLabelResolver;
import com.enterprise.kb.rag.mapper.KbRagQueryFeedbackMapper;
import com.enterprise.kb.rag.mapper.KbRagQueryHistoryMapper;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

/**
 * 【P3-08】RAG 检索历史服务：异步落库、分页查询、删除。
 *
 * <p><b>① 绝不阻塞主链路</b>：写入走 {@link #recordAsync} —— 在<b>请求线程</b>内把要落库的实体
 * 组装好（含登录用户ID），然后提交到项目既有的异步任务线程池
 * （{@link AsyncConfig#VECTORIZE_EXECUTOR}，IO 密集型池，已挂 {@code ContextCopyingTaskDecorator}）。
 * 提交阶段若被拒绝（池满）只记失败指标与 WARN，<b>不抛异常</b>；
 * 落库阶段的任何异常同样只记指标与日志，检索与答案返回不受影响。</p>
 *
 * <p><b>② 只存检索信息</b>：落库字段只有 query、检索参数、召回分片摘要、状态、耗时、知识库集合。
 * 本服务<b>没有任何</b>写入"大模型回答"的入口，实体与表结构里也没有对应字段。</p>
 *
 * <p><b>③ 数据权限</b>：查询与删除一律带上 {@code user_id} 条件（SQL 层兜底），
 * 普通用户只能读写自己的记录；管理员可在查询时用 {@code allUsers=true} 查看全部用户记录，
 * 但<b>删除仍然仅限本人</b>（管理员的多出来的能力是"看"，不是"替别人删"）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class RagQueryHistoryService {

    /** query 入库最大字符数（列宽 1000，留 1 个字符给省略号） */
    public static final int QUERY_MAX = 999;

    /** 分片摘要入库最大字符数（列宽 2000，留 1 个字符给省略号） */
    public static final int SUMMARY_MAX = 1999;

    /** 分片摘要最多记录多少个分片（防止超长上下文把摘要写爆） */
    public static final int SUMMARY_MAX_CHUNKS = 50;

    /** 单次批量删除上限（与 DTO 校验保持一致，服务层再兜一次） */
    public static final int BATCH_MAX = 100;

    /** 检索模式：单库 */
    public static final String MODE_SINGLE = "single";

    /** 检索模式：多库并行 */
    public static final String MODE_PARALLEL = "parallel";

    /** 分页单页上限 */
    public static final long PAGE_SIZE_MAX = 100L;

    /** 省略号（截断标记） */
    private static final String ELLIPSIS = "…";

    private final KbRagQueryHistoryMapper historyMapper;

    private final RagRetrievalMetrics metrics;

    private final ObjectMapper objectMapper;

    /** 落库线程池：复用项目既有异步线程池（不新建线程、不阻塞请求线程） */
    private final ThreadPoolTaskExecutor historyExecutor;

    /** 【P3-09】检索历史详情处的关联查询：回显当前用户已提交的反馈 */
    private final KbRagQueryFeedbackMapper feedbackMapper;

    /**
     * 【P4-03】落库失败兜底（outbox 重试/死信）。
     *
     * <p><b>为什么用字段注入</b>：本服务构造器被存量 P3-08/P3-09 单测按参数顺序固定，
     * 加构造参数会连带改一堆用例；兜底是旁路能力，缺省（单测/精简环境）时回退旧行为即可。</p>
     */
    @Autowired(required = false)
    private RetrievalHistoryOutboxService outboxService;

    public RagQueryHistoryService(KbRagQueryHistoryMapper historyMapper,
                                  RagRetrievalMetrics metrics,
                                  ObjectMapper objectMapper,
                                  @Qualifier(AsyncConfig.VECTORIZE_EXECUTOR) ThreadPoolTaskExecutor historyExecutor,
                                  KbRagQueryFeedbackMapper feedbackMapper) {
        this.historyMapper = historyMapper;
        this.metrics = metrics;
        this.objectMapper = objectMapper;
        this.historyExecutor = historyExecutor;
        this.feedbackMapper = feedbackMapper;
    }

    // ------------------------------------------------------------------
    // 写入
    // ------------------------------------------------------------------

    /**
     * 异步落库（<b>必须在请求线程内调用</b>：需要在此刻拿到登录用户ID）。
     *
     * <p>提交失败（线程池满/停机）只记失败指标，不向上抛——保证检索主链路不受影响。</p>
     *
     * @param history 已组装好的历史实体
     */
    public void recordAsync(KbRagQueryHistory history) {
        if (history == null) {
            return;
        }
        try {
            historyExecutor.execute(() -> saveSafely(history));
        } catch (Exception ex) {
            metrics.recordHistorySave(RagMetricsConstant.STATUS_FAIL, 0L);
            log.warn("【P3-08】检索历史异步提交失败（不影响检索） | userId={} | 原因={}",
                    history.getUserId(), ex.getMessage());
        }
    }

    /**
     * 真正落库（在异步线程内执行）。
     *
     * <p>任何异常都只记失败指标与 WARN：历史记录丢一条是可以接受的，
     * "因为写历史把检索/答案返回搞挂"是不可接受的。</p>
     *
     * @param history 历史实体
     */
    void saveSafely(KbRagQueryHistory history) {
        // 【P4-03】有兜底组件时全部交给它：成功/失败打点、失败进 outbox、后台重试
        if (outboxService != null) {
            outboxService.saveOrEnqueue(history);
            return;
        }
        long startAt = System.currentTimeMillis();
        try {
            historyMapper.insert(history);
            metrics.recordHistorySave(RagMetricsConstant.STATUS_SUCCESS,
                    System.currentTimeMillis() - startAt);
        } catch (Exception ex) {
            metrics.recordHistorySave(RagMetricsConstant.STATUS_FAIL,
                    System.currentTimeMillis() - startAt);
            log.warn("【P3-08】检索历史落库失败（不影响检索） | userId={} | 原因={}",
                    history.getUserId(), ex.getMessage());
        }
    }

    /**
     * 组装历史实体（含查询截断、摘要截断、知识库列表 JSON 化）。
     *
     * <p>本方法<b>只接收检索阶段产出</b>：入参里没有、也不允许出现大模型回答文本。</p>
     *
     * @param userId     检索发起人
     * @param kbIds      本次检索的知识库范围
     * @param query      检索 query
     * @param topK       检索入参 topK
     * @param minScore   检索入参 minScore
     * @param searchMode 检索模式（single / parallel）
     * @param status     检索状态（success / partial_fail / fail）
     * @param elapsedMs  检索耗时
     * @param chunks     召回分片（可为空）
     * @return 历史实体
     */
    public KbRagQueryHistory build(Long userId, List<Long> kbIds, String query, Integer topK, Double minScore,
                                   String searchMode, String status, long elapsedMs, List<RagChunk> chunks) {
        // 【P3-12】无召回统计入参时传 -1（未知）：只按 query 长度判定标签，不臆造"无召回/重排全过滤"
        return build(userId, kbIds, query, topK, minScore, searchMode, status, elapsedMs, chunks, -1, -1);
    }

    /**
     * 【P3-12】组装历史实体，并顺带把失败案例自动标签写进 {@code extra_json}。
     *
     * <p>这是 {@link #build(Long, List, String, Integer, Double, String, String, long, List)}
     * 的<b>增参重载</b>：老签名原样保留并委托到本方法（传 -1 表示"召回信息未知"），
     * 因此 P3-08 的调用点与单测都无需改动，存量行为完全不变。</p>
     *
     * <p>标签只写 {@code extra_json}（唯一新增列，可空），<b>不改动任何既有列</b>的取值与含义；
     * 写标签失败也只是少一条标签，绝不影响历史落库。</p>
     *
     * @param userId         检索发起人
     * @param kbIds          本次检索的知识库范围
     * @param query          检索 query（<b>原始长度</b>用于判定 query_too_long）
     * @param topK           检索入参 topK
     * @param minScore       检索入参 minScore
     * @param searchMode     检索模式（single / parallel）
     * @param status         检索状态（success / partial_fail / fail）
     * @param elapsedMs      检索耗时
     * @param chunks         召回分片（可为空）
     * @param candidateCount 向量召回候选数（重排前；负数=未知）
     * @param filteredCount  权限兜底剔除的分片数（负数=未知）
     * @return 历史实体
     */
    public KbRagQueryHistory build(Long userId, List<Long> kbIds, String query, Integer topK, Double minScore,
                                   String searchMode, String status, long elapsedMs, List<RagChunk> chunks,
                                   int candidateCount, int filteredCount) {
        KbRagQueryHistory history = new KbRagQueryHistory();
        history.setUserId(userId);
        history.setKbIds(serializeKbIds(kbIds));
        history.setQueryText(truncate(query, QUERY_MAX));
        history.setTopK(topK);
        history.setMinScore(minScore);
        history.setSearchMode(searchMode);
        history.setStatus(status);
        history.setElapsedMs(Math.max(0L, elapsedMs));
        history.setChunkCount(chunks == null ? 0 : chunks.size());
        history.setChunkSummary(buildSummary(chunks));
        history.setExtraJson(buildCaseLabels(query, candidateCount, filteredCount, chunks));
        history.setCreateTime(LocalDateTime.now());
        return history;
    }

    /**
     * 【P4-03】组装历史实体（带会话与检索策略元信息）。
     *
     * <p>相比 P3-08/P3-12 的签名多了 {@code sessionId} 与四个检索口径字段：
     * 问答链路写入时带上会话ID（会话卡片展开要按它回查），检索链路写入时带上
     * 策略/融合/阈值/各源召回数（排查"为什么两次同样 query 结果不同"靠它）。</p>
     *
     * <p>全部新字段<b>可空</b>，因此老调用点与存量数据的行为不变。</p>
     *
     * @param userId            检索发起人
     * @param sessionId         会话ID（纯检索接口传 null）
     * @param kbIds             知识库范围
     * @param query             检索 query
     * @param topK              topK
     * @param minScore          minScore
     * @param searchMode        检索模式
     * @param status            状态
     * @param elapsedMs         耗时
     * @param chunks            召回分片
     * @param candidateCount    候选数（负数=未知）
     * @param filteredCount     权限剔除数（负数=未知）
     * @param retrievalStrategy 检索策略（AUTO/VECTOR_ONLY/BM25_ONLY/MIX）
     * @param fusionStrategy    融合策略（RRF/WEIGHT_SUM）
     * @param rerankThreshold   重排阈值
     * @param sourcesJson       各源召回数 JSON
     * @return 历史实体
     */
    public KbRagQueryHistory build(Long userId, String sessionId, List<Long> kbIds, String query,
                                   Integer topK, Double minScore, String searchMode, String status,
                                   long elapsedMs, List<RagChunk> chunks, int candidateCount,
                                   int filteredCount, String retrievalStrategy, String fusionStrategy,
                                   Double rerankThreshold, String sourcesJson) {
        KbRagQueryHistory history = build(userId, kbIds, query, topK, minScore, searchMode, status,
                elapsedMs, chunks, candidateCount, filteredCount);
        history.setSessionId(truncate(sessionId, 64));
        history.setRetrievalStrategy(truncate(retrievalStrategy, 16));
        history.setFusionStrategy(truncate(fusionStrategy, 16));
        history.setRerankThreshold(rerankThreshold);
        history.setSourcesJson(truncate(sourcesJson, 500));
        return history;
    }

    /**
     * 【P3-12】计算并序列化失败案例自动标签。
     *
     * <p>整段异常只降级为"无标签"：标签是<b>可观测性附加物</b>，不能因为它把检索历史的落库搞挂。</p>
     *
     * @param query          原始 query
     * @param candidateCount 召回候选数（负数=未知）
     * @param filteredCount  权限剔除数（负数=未知）
     * @param chunks         最终分片
     * @return {@code {"case_labels":[...]}}；无标签返回 {@code null}
     */
    private String buildCaseLabels(String query, int candidateCount, int filteredCount, List<RagChunk> chunks) {
        try {
            List<RagCaseLabel> labels = RagCaseLabelResolver.resolve(query, candidateCount, filteredCount,
                    chunks, QUERY_MAX);
            if (labels.isEmpty()) {
                return null;
            }
            for (RagCaseLabel label : labels) {
                metrics.recordCaseLabel(label.getCode());
            }
            return RagCaseLabelCodec.toJson(objectMapper, labels);
        } catch (Exception ex) {
            log.warn("【P3-12】自动标签生成失败（按无标签落库，不影响检索） | 原因={}", ex.getMessage());
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 查询
    // ------------------------------------------------------------------

    /**
     * 分页查询检索历史。
     *
     * @param query 查询条件
     * @return 分页结果（创建时间倒序）
     */
    public PageResult<RagQueryHistoryResponse> page(RagQueryHistoryQuery query) {
        LoginUser loginUser = requireLogin();
        RagQueryHistoryQuery condition = query == null ? new RagQueryHistoryQuery() : query;
        long pageNo = validatePageNo(condition.getCurrent());
        long pageSize = validatePageSize(condition.getSize());
        validateTimeRange(condition.getStartTime(), condition.getEndTime());

        // 管理员且显式要求时才看全部；其余情况一律只看自己（非管理员传 allUsers=true 会被静默忽略）
        boolean allUsers = isAdmin(loginUser) && Boolean.TRUE.equals(condition.getAllUsers());
        Long userIdFilter = allUsers ? null : loginUser.getUserId();
        String kbIdJson = condition.getKbId() == null ? null : String.valueOf(condition.getKbId());

        String sessionId = condition.getSessionId() == null || condition.getSessionId().isBlank()
                ? null : condition.getSessionId().trim();

        // 【P4-03】带会话条件时走独立语句：存量 pageHistory/countHistory 的签名保持不变，
        // 避免为了一个可选筛选条件去改 P3-08 的既有方法（那会连带改动存量单测）。
        long total = sessionId == null
                ? historyMapper.countHistory(userIdFilter, kbIdJson, condition.getStartTime(), condition.getEndTime())
                : historyMapper.countHistoryBySession(userIdFilter, kbIdJson, sessionId,
                        condition.getStartTime(), condition.getEndTime());
        if (total <= 0) {
            return new PageResult<>(List.of(), 0L, pageNo, pageSize);
        }
        List<KbRagQueryHistory> rows = sessionId == null
                ? historyMapper.pageHistory(userIdFilter, kbIdJson, condition.getStartTime(), condition.getEndTime(),
                        (pageNo - 1) * pageSize, pageSize)
                : historyMapper.pageHistoryBySession(userIdFilter, kbIdJson, sessionId,
                        condition.getStartTime(), condition.getEndTime(), (pageNo - 1) * pageSize, pageSize);
        List<RagQueryHistoryResponse> records = rows
                .stream()
                .map(entity -> RagQueryHistoryResponse.of(entity, objectMapper))
                .toList();
        return new PageResult<>(records, total, pageNo, pageSize);
    }

    /**
     * 【P4-03】按会话查检索历史（前端展开历史会话卡片时回填）。
     *
     * <p>权限：普通用户只能查自己的会话（SQL 层带 {@code user_id}）；
     * 管理员可查任意会话（与"查看全部"口径一致，属于"看"的能力）。</p>
     *
     * @param sessionId 会话ID
     * @param allUsers  是否看全部用户（仅管理员生效）
     * @param limit     最多返回条数（1~200）
     * @return 历史记录（创建时间正序）
     */
    public List<RagQueryHistoryResponse> listBySession(String sessionId, Boolean allUsers, Integer limit) {
        LoginUser loginUser = requireLogin();
        if (sessionId == null || sessionId.isBlank()) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "会话ID不能为空");
        }
        int max = limit == null ? 50 : Math.min(Math.max(limit, 1), 200);
        boolean viewAll = isAdmin(loginUser) && Boolean.TRUE.equals(allUsers);
        Long userIdFilter = viewAll ? null : loginUser.getUserId();
        return historyMapper.listBySession(sessionId.trim(), userIdFilter, max).stream()
                .map(entity -> RagQueryHistoryResponse.of(entity, objectMapper))
                .toList();
    }

    // ------------------------------------------------------------------
    // 【P3-09】检索历史详情处的关联查询
    // ------------------------------------------------------------------

    /**
     * 【P3-09】校验检索历史归属：该记录必须属于指定用户。
     *
     * <p>这是"用户只能给自己的检索记录提交反馈"的<b>唯一判定入口</b>：
     * 反馈提交与反馈回显都先过这里，避免各处各写一套归属判断。</p>
     *
     * <p>不存在与"属于他人"返回同一个错误码（{@code 30020}）：
     * 区分二者等于允许通过错误码探测他人记录是否存在。</p>
     *
     * @param historyId 检索历史ID
     * @param userId    期望的归属用户ID
     * @return 检索历史实体
     */
    public KbRagQueryHistory requireOwned(Long historyId, Long userId) {
        if (historyId == null || historyId <= 0) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "检索历史ID必须为正整数");
        }
        KbRagQueryHistory history = historyMapper.selectById(historyId);
        if (history == null || userId == null || !Objects.equals(history.getUserId(), userId)) {
            throw new BusinessException(ResultCode.RAG_HISTORY_NOT_FOUND);
        }
        return history;
    }

    /**
     * 【P3-09】按ID读取检索历史（<b>不做权限判定</b>，访问规则由调用方决定）。
     *
     * <p>提供给"本人或管理员"这类更宽的访问场景（如管理端反馈列表跳转详情），
     * 避免调用方绕过本服务直接访问 Mapper。</p>
     *
     * @param historyId 检索历史ID
     * @return 检索历史；不存在返回 null
     */
    public KbRagQueryHistory findById(Long historyId) {
        if (historyId == null || historyId <= 0) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "检索历史ID必须为正整数");
        }
        return historyMapper.selectById(historyId);
    }

    /**
     * 【P3-09】关联查询：<b>当前登录用户</b>对某条检索历史的反馈（详情弹窗回显用）。
     *
     * <p>先做归属校验再查反馈：既保证"只能看自己记录的反馈"，
     * 也保证未提交过反馈时返回 null 而不是他人的反馈。</p>
     *
     * @param historyId 检索历史ID
     * @return 反馈出参；未提交过返回 null
     */
    public RagQueryFeedbackResponse findMyFeedback(Long historyId) {
        LoginUser loginUser = requireLogin();
        requireOwned(historyId, loginUser.getUserId());
        return feedbackMapper.selectResponseByUserAndHistory(loginUser.getUserId(), historyId);
    }

    // ------------------------------------------------------------------
    // 删除
    // ------------------------------------------------------------------

    /**
     * 删除单条（只能删自己的；不存在或非本人一律 30020，不区分以免泄露他人记录存在性）。
     *
     * @param id 记录ID
     * @return 删除条数（恒为 1）
     */
    public long delete(Long id) {
        LoginUser loginUser = requireLogin();
        if (id == null || id <= 0) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "记录ID必须为正整数");
        }
        int removed = historyMapper.deleteByIdAndUser(id, loginUser.getUserId());
        if (removed <= 0) {
            throw new BusinessException(ResultCode.RAG_HISTORY_NOT_FOUND);
        }
        log.info("【P3-08】检索历史删除 | userId={} | id={}", loginUser.getUserId(), id);
        return removed;
    }

    /**
     * 批量删除（只能删自己的；他人记录会被 SQL 的 user_id 条件过滤掉，不会报错也不会误删）。
     *
     * @param ids 记录ID列表
     * @return 实际删除条数
     */
    public long deleteBatch(List<Long> ids) {
        LoginUser loginUser = requireLogin();
        if (ids == null || ids.isEmpty()) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "请选择要删除的检索历史");
        }
        List<Long> distinctIds = ids.stream().filter(Objects::nonNull).filter(id -> id > 0).distinct().toList();
        if (distinctIds.isEmpty()) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "记录ID必须为正整数");
        }
        if (distinctIds.size() > BATCH_MAX) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "单次最多删除 " + BATCH_MAX + " 条检索历史");
        }
        int removed = historyMapper.deleteOwnedBatch(distinctIds, loginUser.getUserId());
        log.info("【P3-08】检索历史批量删除 | userId={} | 请求={} 条 | 实际删除={} 条",
                loginUser.getUserId(), distinctIds.size(), removed);
        return removed;
    }

    // ------------------------------------------------------------------
    // 内部工具
    // ------------------------------------------------------------------

    /**
     * 取当前登录用户（未登录直接 20001）。
     *
     * @return 登录用户
     */
    private LoginUser requireLogin() {
        LoginUser loginUser = SecurityUtils.getLoginUserOrNull();
        if (loginUser == null) {
            throw new BusinessException(ResultCode.UNAUTHORIZED);
        }
        return loginUser;
    }

    /**
     * 是否管理员（ROLE_ADMIN）——只有管理员能查看全部用户的检索历史。
     *
     * @param loginUser 登录用户
     * @return true=管理员
     */
    private boolean isAdmin(LoginUser loginUser) {
        return loginUser.getRoleCodes() != null && loginUser.getRoleCodes().contains("ROLE_ADMIN");
    }

    /**
     * 校验页码。
     *
     * @param current 页码
     * @return 合法页码
     */
    private long validatePageNo(Long current) {
        long pageNo = current == null ? 1L : current;
        if (pageNo < 1L) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "页码不能小于 1");
        }
        return pageNo;
    }

    /**
     * 校验每页条数。
     *
     * @param size 每页条数
     * @return 合法条数
     */
    private long validatePageSize(Long size) {
        long pageSize = size == null ? 10L : size;
        if (pageSize < 1L) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "每页条数不能小于 1");
        }
        if (pageSize > PAGE_SIZE_MAX) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "每页条数不能超过 " + PAGE_SIZE_MAX);
        }
        return pageSize;
    }

    /**
     * 校验时间范围。
     *
     * @param startTime 起始时间（可空）
     * @param endTime   结束时间（可空）
     */
    private void validateTimeRange(LocalDateTime startTime, LocalDateTime endTime) {
        if (startTime != null && endTime != null && startTime.isAfter(endTime)) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "开始时间不能晚于结束时间");
        }
    }

    /**
     * 知识库列表序列化为 JSON 数组（失败返回 null，不让历史写入拖累检索）。
     *
     * @param kbIds 知识库ID列表
     * @return JSON 字符串
     */
    private String serializeKbIds(List<Long> kbIds) {
        if (kbIds == null || kbIds.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(kbIds.stream().filter(Objects::nonNull).distinct().toList());
        } catch (Exception ex) {
            log.warn("【P3-08】知识库列表序列化失败（按空处理） | 原因={}", ex.getMessage());
            return null;
        }
    }

    /**
     * 构建召回分片摘要：{@code chunkId=1,docId=2,kbId=3,score=0.87}，多条用 {@code " | "} 连接。
     *
     * <p>只记 ID 与分数，<b>不记分片正文</b>；条数与总长度双重截断，保证不超列宽。</p>
     *
     * @param chunks 召回分片
     * @return 摘要（无分片返回 null）
     */
    private String buildSummary(List<RagChunk> chunks) {
        if (chunks == null || chunks.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (RagChunk chunk : chunks) {
            if (count >= SUMMARY_MAX_CHUNKS) {
                break;
            }
            String entry = "chunkId=" + chunk.getChunkId() + ",docId=" + chunk.getDocId()
                    + ",kbId=" + chunk.getKbId() + ",score=" + chunk.getScore();
            int extra = entry.length() + (sb.length() == 0 ? 0 : 3);
            if (sb.length() + extra > SUMMARY_MAX) {
                break;
            }
            if (sb.length() > 0) {
                sb.append(" | ");
            }
            sb.append(entry);
            count++;
        }
        if (count < chunks.size()) {
            sb.append(sb.length() == 0 ? "" : " | ").append(ELLIPSIS);
        }
        return truncate(sb.toString(), SUMMARY_MAX);
    }

    /**
     * 超长截断（保留前 {@code max} 个字符 + 省略号，总长度不超过 {@code max + 1}）。
     *
     * @param text 原文本
     * @param max  最大字符数
     * @return 截断后的文本
     */
    private String truncate(String text, int max) {
        if (text == null) {
            return null;
        }
        if (text.length() <= max) {
            return text;
        }
        return text.substring(0, max) + ELLIPSIS;
    }
}
