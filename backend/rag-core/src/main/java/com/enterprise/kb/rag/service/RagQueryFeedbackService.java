package com.enterprise.kb.rag.service;

import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.security.LoginUser;
import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.rag.dto.RagQueryFeedbackDetailResponse;
import com.enterprise.kb.rag.dto.RagQueryFeedbackQuery;
import com.enterprise.kb.rag.dto.RagQueryFeedbackResponse;
import com.enterprise.kb.rag.dto.RagQueryFeedbackSubmitRequest;
import com.enterprise.kb.rag.dto.RagQueryHistoryResponse;
import com.enterprise.kb.rag.entity.KbRagQueryFeedback;
import com.enterprise.kb.rag.entity.KbRagQueryHistory;
import com.enterprise.kb.rag.mapper.KbRagQueryFeedbackMapper;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * 【P3-09】检索结果反馈服务（点赞/点踩）。
 *
 * <p><b>业务规则</b>：</p>
 * <ol>
 *     <li><b>归属校验</b>：只能对<b>自己产生的检索记录</b>提交反馈——统一走
 *         {@link RagQueryHistoryService#requireOwned}，非本人一律 30020（不区分"不存在"以免探测）；</li>
 *     <li><b>唯一反馈</b>：一条检索历史 + 一个用户只有一条反馈。应用层"先查再插"在并发下会穿透，
 *         因此以数据库唯一索引 {@code idx_user_history} 兜底，插入冲突时<b>回落为更新</b>
 *         （语义上正是"重复提交 = 修改反馈"）；</li>
 *     <li><b>可修改</b>：再次提交可切换点赞/点踩、补充或清空评语（更新 {@code update_time}）；</li>
 *     <li><b>管理员只读</b>：管理端只能分页查看全量反馈，本服务<b>不提供</b>任何"改/删他人反馈"的入口。</li>
 * </ol>
 *
 * <p><b>同步执行</b>：反馈是用户的一次轻量交互（单行 upsert），需求明确要求同步返回结果，
 * 因此不引入异步（与 P3-08 的历史落库策略不同，那里是"可丢的观测数据"，
 * 这里必须让用户立刻看到"提交成功"）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class RagQueryFeedbackService {

    /** 评语最大字符数（与列宽一致） */
    public static final int COMMENT_MAX = 500;

    /** 分页单页上限 */
    public static final long PAGE_SIZE_MAX = 100L;

    /** 截断标记 */
    private static final String ELLIPSIS = "…";

    private final KbRagQueryFeedbackMapper feedbackMapper;

    /** 归属校验与历史详情读取（P3-08 提供；本服务不直接访问历史 Mapper） */
    private final RagQueryHistoryService historyService;

    private final RagRetrievalMetrics metrics;

    private final ObjectMapper objectMapper;

    public RagQueryFeedbackService(KbRagQueryFeedbackMapper feedbackMapper,
                                   RagQueryHistoryService historyService,
                                   RagRetrievalMetrics metrics,
                                   ObjectMapper objectMapper) {
        this.feedbackMapper = feedbackMapper;
        this.historyService = historyService;
        this.metrics = metrics;
        this.objectMapper = objectMapper;
    }

    // ------------------------------------------------------------------
    // 提交 / 更新
    // ------------------------------------------------------------------

    /**
     * 提交或更新反馈（同一条检索历史重复提交即为更新）。
     *
     * @param request 提交入参
     * @return 提交后的反馈
     */
    public RagQueryFeedbackResponse submit(RagQueryFeedbackSubmitRequest request) {
        long startAt = System.currentTimeMillis();
        String typeTag = null;
        try {
            LoginUser loginUser = requireLogin();
            Long userId = loginUser.getUserId();
            String type = normalizeType(request == null ? null : request.getFeedbackType());
            typeTag = type;
            Long historyId = request.getQueryHistoryId();

            // ① 归属校验：检索历史必须属于当前用户（越权提交在此被拦下）
            historyService.requireOwned(historyId, userId);
            String comment = truncateComment(request.getFeedbackComment());
            LocalDateTime now = LocalDateTime.now();

            // ② 已有反馈 → 更新；没有 → 插入（插入撞唯一约束 → 回落为更新）
            KbRagQueryFeedback existing = feedbackMapper.selectByUserAndHistory(userId, historyId);
            if (existing == null) {
                KbRagQueryFeedback entity = new KbRagQueryFeedback();
                entity.setQueryHistoryId(historyId);
                entity.setUserId(userId);
                entity.setFeedbackType(type);
                entity.setFeedbackComment(comment);
                entity.setCreateTime(now);
                entity.setUpdateTime(now);
                try {
                    feedbackMapper.insert(entity);
                    return finish(typeTag, startAt, RagQueryFeedbackResponse.of(entity));
                } catch (DuplicateKeyException ex) {
                    // 并发重复提交：唯一索引 idx_user_history 兜住了第二条记录，这里改为更新
                    log.info("【P3-09】反馈并发重复提交，回落为更新 | userId={} | historyId={}", userId, historyId);
                    existing = feedbackMapper.selectByUserAndHistory(userId, historyId);
                    if (existing == null) {
                        throw ex;
                    }
                }
            }
            feedbackMapper.updateFeedback(existing.getId(), userId, type, comment, now);
            existing.setFeedbackType(type);
            existing.setFeedbackComment(comment);
            existing.setUpdateTime(now);
            return finish(typeTag, startAt, RagQueryFeedbackResponse.of(existing));
        } catch (RuntimeException ex) {
            metrics.recordFeedbackSubmit(typeTag, RagMetricsConstant.STATUS_FAIL,
                    System.currentTimeMillis() - startAt);
            throw ex;
        }
    }

    // ------------------------------------------------------------------
    // 查询
    // ------------------------------------------------------------------

    /**
     * 查询当前用户对某条检索历史的反馈（详情弹窗回显）。
     *
     * <p>实现直接委托给 {@link RagQueryHistoryService#findMyFeedback}：
     * "检索历史详情处的关联查询"只有一份实现，避免两处口径漂移。</p>
     *
     * @param historyId 检索历史ID
     * @return 反馈；未提交过返回 null
     */
    public RagQueryFeedbackResponse myFeedback(Long historyId) {
        return historyService.findMyFeedback(historyId);
    }

    /**
     * 检索历史详情 + 该记录的反馈（供详情弹窗与"反馈列表跳转检索历史"使用）。
     *
     * <p><b>访问规则</b>：本人记录，或管理员（与 P3-08"管理员可查看全部用户检索历史"一致，
     * 不新增特权）；其他情况一律 30020。</p>
     *
     * @param historyId 检索历史ID
     * @return 历史摘要 + 反馈
     */
    public RagQueryFeedbackDetailResponse historyDetail(Long historyId) {
        LoginUser loginUser = requireLogin();
        KbRagQueryHistory history = historyService.findById(historyId);
        if (history == null) {
            throw new BusinessException(ResultCode.RAG_HISTORY_NOT_FOUND);
        }
        boolean owner = Objects.equals(history.getUserId(), loginUser.getUserId());
        if (!owner && !isAdmin(loginUser)) {
            throw new BusinessException(ResultCode.RAG_HISTORY_NOT_FOUND);
        }
        // 取"该条历史所属用户"的反馈：本人场景即"我的反馈"，管理员场景即被查看用户的反馈
        RagQueryFeedbackResponse feedback = feedbackMapper.selectResponseByUserAndHistory(
                history.getUserId(), historyId);
        return RagQueryFeedbackDetailResponse.builder()
                .history(RagQueryHistoryResponse.of(history, objectMapper))
                .feedback(feedback)
                .build();
    }

    /**
     * 管理端分页查看全量反馈（仅管理员）。
     *
     * @param query 查询条件（时间范围 / 反馈类型 / 分页）
     * @return 分页结果（最近更新在前）
     */
    public PageResult<RagQueryFeedbackResponse> page(RagQueryFeedbackQuery query) {
        LoginUser loginUser = requireLogin();
        // 权限码 rag:feedback:list 只授予管理员；这里再做一次角色判定（纵深防御）
        if (!isAdmin(loginUser)) {
            throw new BusinessException(ResultCode.FORBIDDEN, "仅管理员可查看全量反馈");
        }
        RagQueryFeedbackQuery condition = query == null ? new RagQueryFeedbackQuery() : query;
        long pageNo = validatePageNo(condition.getCurrent());
        long pageSize = validatePageSize(condition.getSize());
        validateTimeRange(condition.getStartTime(), condition.getEndTime());
        String type = normalizeOptionalType(condition.getFeedbackType());

        long total = feedbackMapper.countFeedbacks(condition.getStartTime(), condition.getEndTime(), type);
        if (total <= 0) {
            return new PageResult<>(List.of(), 0L, pageNo, pageSize);
        }
        List<RagQueryFeedbackResponse> records = feedbackMapper.pageFeedbacks(condition.getStartTime(),
                condition.getEndTime(), type, (pageNo - 1) * pageSize, pageSize);
        return new PageResult<>(records, total, pageNo, pageSize);
    }

    // ------------------------------------------------------------------
    // 内部工具
    // ------------------------------------------------------------------

    /**
     * 记录成功指标并返回响应。
     *
     * @param type   反馈类型（指标标签）
     * @param startAt 起始时间戳
     * @param response 响应
     * @return 响应
     */
    private RagQueryFeedbackResponse finish(String type, long startAt, RagQueryFeedbackResponse response) {
        metrics.recordFeedbackSubmit(type, RagMetricsConstant.STATUS_SUCCESS,
                System.currentTimeMillis() - startAt);
        return response;
    }

    /**
     * 取当前登录用户（未登录 20001）。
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
     * 是否管理员。
     *
     * @param loginUser 登录用户
     * @return true=管理员
     */
    private boolean isAdmin(LoginUser loginUser) {
        return loginUser.getRoleCodes() != null && loginUser.getRoleCodes().contains("ROLE_ADMIN");
    }

    /**
     * 反馈类型枚举校验（必填场景）。
     *
     * @param type 原始类型
     * @return 归一化后的类型（like / dislike）
     */
    private String normalizeType(String type) {
        String normalized = normalizeOptionalType(type);
        if (normalized == null) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "反馈类型不能为空");
        }
        return normalized;
    }

    /**
     * 反馈类型枚举校验（可选场景：空表示不筛选）。
     *
     * @param type 原始类型
     * @return 归一化后的类型；空返回 null
     */
    private String normalizeOptionalType(String type) {
        if (type == null || type.isBlank()) {
            return null;
        }
        String normalized = type.trim().toLowerCase(Locale.ROOT);
        if (!RagMetricsConstant.FEEDBACK_LIKE.equals(normalized)
                && !RagMetricsConstant.FEEDBACK_DISLIKE.equals(normalized)) {
            throw new BusinessException(ResultCode.PARAM_ERROR,
                    "反馈类型仅支持 like（点赞）或 dislike（点踩）");
        }
        return normalized;
    }

    /**
     * 评语截断兜底（接口层已用 @Size 校验；此处防止绕过接口的内部调用写爆列宽）。
     *
     * @param comment 原始评语
     * @return 截断后的评语；空白返回 null（存 NULL 而不是空串）
     */
    private String truncateComment(String comment) {
        if (comment == null) {
            return null;
        }
        String trimmed = comment.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() <= COMMENT_MAX) {
            return trimmed;
        }
        return trimmed.substring(0, COMMENT_MAX - 1) + ELLIPSIS;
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
}
