package com.enterprise.kb.rag.service;

import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.security.LoginUser;
import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.knowledgebase.service.KbMembershipService;
import com.enterprise.kb.rag.dto.RagCaseLabelVO;
import com.enterprise.kb.rag.dto.RagFailureCaseExportRowVO;
import com.enterprise.kb.rag.dto.RagFailureCaseQuery;
import com.enterprise.kb.rag.dto.RagFailureCaseVO;
import com.enterprise.kb.rag.label.RagCaseLabel;
import com.enterprise.kb.rag.label.RagCaseLabelCodec;
import com.enterprise.kb.rag.label.RagLabelFilter;
import com.enterprise.kb.rag.mapper.RagFailureCaseMapper;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 【P3-11】失败案例挖掘服务（<b>纯只读</b>：分页预览 + CSV 导出）。
 *
 * <p><b>案例定义</b>：检索失败（{@code fail}/{@code partial_fail}）<b>或</b>用户点踩（{@code dislike}），
 * 再叠加知识库、状态、反馈类型、关键词筛选——即"BadCase 候选集"，用于算法与知识库运维分析、
 * 制作 RAG 测试集。</p>
 *
 * <p><b>四条硬约束</b>：</p>
 * <ol>
 *     <li><b>只读</b>：只调用统计 Mapper 的查询，没有任何写入/更新/删除；</li>
 *     <li><b>查询保护</b>：时间范围必填（默认最近 7 天）、含首尾最多 90 天，超出直接拒绝；</li>
 *     <li><b>导出保护</b>：单次最多 {@value #EXPORT_MAX} 条，超出**明确报错要求缩小范围**，
 *         而不是静默截断——静默截断会让用户以为导全了，做出错误的测试集；</li>
 *     <li><b>数据权限</b>：管理员全量；其他角色下推可读知识库范围，且返回的
 *         {@code kbIds/kbNames} 也会**按权限裁剪**——不泄露无权知识库的存在与名称。</li>
 * </ol>
 *
 * <p><b>脱敏</b>：导出只包含 query、知识库名称/ID、检索状态、反馈类型、用户评语、检索时间、
 * chunk 摘要；<b>不含文档原文、不含用户ID/用户名等隐私字段</b>（见
 * {@link RagFailureCaseExportRowVO}，类型里根本没有这些字段）。</p>
 *
 * <p><b>【P3-12】标签筛选与标签列</b>：</p>
 * <ul>
 *     <li>读时标签 = 落库标签（{@code extra_json.case_labels}）<b>∪</b> 派生标签（反馈为点踩 →
 *         {@code user_dislike}）；派生标签<b>不落库</b>，因为用户可以在检索之后才点踩/取消点踩；</li>
 *     <li>筛选语义是<b>任一命中（OR）</b>：{@code user_dislike} 走反馈表条件，
 *         其余标签走 {@code JSON_OVERLAPS}（<b>不能用 {@code JSON_CONTAINS}：它是子集语义，多选会变成 AND</b>）；</li>
 *     <li>未知标签编码<b>直接拒绝</b>而不是静默忽略——静默忽略会返回"全量"结果，用户以为筛过了。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class RagFailureCaseService {

    /** 复用 P3-10 质量看板的权限码常量（同一常量来源，两个功能永远不会不一致） */
    public static final String PERM_QUALITY_VIEW = RagQualityStatService.PERM_QUALITY_VIEW;

    /** 单次查询允许的最大时间跨度（天，含首尾） */
    public static final int MAX_RANGE_DAYS = 90;

    /** 未指定时间范围时的默认跨度（天，含今天） */
    public static final int DEFAULT_RANGE_DAYS = 7;

    /** 单次导出条数上限 */
    public static final int EXPORT_MAX = 1000;

    /** 分页单页上限 */
    public static final long PAGE_SIZE_MAX = 100L;

    /** 知识库多选上限（避免超长 IN/JSON 条件） */
    public static final int KB_IDS_MAX = 50;

    /** query 关键词最大长度 */
    public static final int KEYWORD_MAX = 100;

    /** 【P3-12】标签筛选最多勾选个数（= 标签总数，纯防御性上限，避免超长 JSON 条件） */
    public static final int LABELS_MAX = 5;

    /** 状态：全部失败 */
    public static final String STATUS_FAIL = "fail";

    /** 状态：部分失败 */
    public static final String STATUS_PARTIAL_FAIL = "partial_fail";

    /** 检索时间格式（导出用） */
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 多值字段在 CSV 中的分隔符 */
    private static final String CSV_LIST_SEPARATOR = " | ";

    private final RagFailureCaseMapper caseMapper;

    private final KbMembershipService kbMembershipService;

    private final RagRetrievalMetrics metrics;

    private final ObjectMapper objectMapper;

    public RagFailureCaseService(RagFailureCaseMapper caseMapper,
                                 KbMembershipService kbMembershipService,
                                 RagRetrievalMetrics metrics,
                                 ObjectMapper objectMapper) {
        this.caseMapper = caseMapper;
        this.kbMembershipService = kbMembershipService;
        this.metrics = metrics;
        this.objectMapper = objectMapper;
    }

    // ------------------------------------------------------------------
    // 分页预览
    // ------------------------------------------------------------------

    /**
     * 分页查询失败案例（多条件筛选）。
     *
     * @param query 查询条件
     * @return 分页结果（检索时间倒序）
     */
    public PageResult<RagFailureCaseVO> page(RagFailureCaseQuery query) {
        try {
            CaseContext ctx = prepare(query);
            long pageNo = validatePageNo(query == null ? null : query.getCurrent());
            long pageSize = validatePageSize(query == null ? null : query.getSize());
            if (ctx.emptyScope()) {
                metrics.recordFailureCaseQuery(RagMetricsConstant.QUERY_TYPE_PAGE,
                        RagMetricsConstant.STATUS_SUCCESS);
                return new PageResult<>(List.of(), 0L, pageNo, pageSize);
            }
            long total = caseMapper.countCases(ctx.start(), ctx.end(), ctx.status(), ctx.feedbackType(),
                    ctx.keywordPattern(), ctx.kbIdsJson(), ctx.scopeKbIdsJson(), ctx.labelFilter());
            if (total <= 0) {
                metrics.recordFailureCaseQuery(RagMetricsConstant.QUERY_TYPE_PAGE,
                        RagMetricsConstant.STATUS_SUCCESS);
                return new PageResult<>(List.of(), 0L, pageNo, pageSize);
            }
            List<RagFailureCaseVO> rows = caseMapper.selectCases(ctx.start(), ctx.end(), ctx.status(),
                    ctx.feedbackType(), ctx.keywordPattern(), ctx.kbIdsJson(), ctx.scopeKbIdsJson(),
                    ctx.labelFilter(), (pageNo - 1) * pageSize, pageSize);
            List<RagFailureCaseVO> records = enrich(rows, ctx);
            metrics.recordFailureCaseQuery(RagMetricsConstant.QUERY_TYPE_PAGE,
                    RagMetricsConstant.STATUS_SUCCESS);
            return new PageResult<>(records, total, pageNo, pageSize);
        } catch (RuntimeException ex) {
            metrics.recordFailureCaseQuery(RagMetricsConstant.QUERY_TYPE_PAGE,
                    RagMetricsConstant.STATUS_FAIL);
            throw ex;
        }
    }

    // ------------------------------------------------------------------
    // CSV 导出
    // ------------------------------------------------------------------

    /**
     * 导出失败案例为 CSV 文本（UTF-8 BOM，Excel 可直接打开）。
     *
     * @param query 查询条件
     * @return CSV 文本（首字符为 BOM）
     */
    public String exportCsv(RagFailureCaseQuery query) {
        try {
            CaseContext ctx = prepare(query);
            List<RagFailureCaseExportRowVO> rows = ctx.emptyScope()
                    ? List.of()
                    : caseMapper.selectExportRows(ctx.start(), ctx.end(), ctx.status(), ctx.feedbackType(),
                            ctx.keywordPattern(), ctx.kbIdsJson(), ctx.scopeKbIdsJson(),
                            ctx.labelFilter(), EXPORT_MAX + 1L);
            if (rows != null && rows.size() > EXPORT_MAX) {
                // 明确报错而不是截断：静默截断会让用户误以为拿到了完整 BadCase 集
                throw new BusinessException(ResultCode.PARAM_ERROR, "匹配案例超过单次导出上限 "
                        + EXPORT_MAX + " 条，请缩小时间范围或增加筛选条件（如指定知识库、状态、反馈类型）");
            }
            List<RagFailureCaseExportRowVO> exportRows = enrichExport(rows == null ? List.of() : rows, ctx);
            String csv = buildCsv(exportRows);
            metrics.recordFailureCaseQuery(RagMetricsConstant.QUERY_TYPE_EXPORT,
                    RagMetricsConstant.STATUS_SUCCESS);
            log.info("【P3-11】失败案例导出 | 条数={} | 区间={} ~ {} | 状态={} | 反馈={} | 关键词={}",
                    exportRows.size(), ctx.start(), ctx.end(), ctx.status(), ctx.feedbackType(),
                    ctx.keywordPattern() == null);
            return csv;
        } catch (RuntimeException ex) {
            metrics.recordFailureCaseQuery(RagMetricsConstant.QUERY_TYPE_EXPORT,
                    RagMetricsConstant.STATUS_FAIL);
            throw ex;
        }
    }

    // ------------------------------------------------------------------
    // 内部：上下文解析与参数保护
    // ------------------------------------------------------------------

    /**
     * 解析查询上下文（权限 → 时间窗口 → 筛选条件 → 知识库范围），并完成全部参数保护。
     *
     * @param query 查询条件
     * @return 上下文
     */
    private CaseContext prepare(RagFailureCaseQuery query) {
        LoginUser loginUser = requirePermission();
        RagFailureCaseQuery condition = query == null ? new RagFailureCaseQuery() : query;

        LocalDateTime endTime = condition.getEndTime() == null ? LocalDateTime.now() : condition.getEndTime();
        LocalDateTime startTime = condition.getStartTime() == null
                ? endTime.minusDays(DEFAULT_RANGE_DAYS - 1L) : condition.getStartTime();
        validateRange(startTime, endTime);

        String status = normalizeStatus(condition.getStatus());
        String feedbackType = normalizeFeedbackType(condition.getFeedbackType());
        String keywordPattern = buildKeywordPattern(condition.getKeyword());
        List<Long> kbIds = normalizeKbIds(condition.getKbIds());
        List<Long> scopeKbIds = resolveKbScope(loginUser);
        RagLabelFilter labelFilter = buildLabelFilter(condition.getLabels());

        return new CaseContext(startTime, endTime, status, feedbackType, keywordPattern,
                kbIds, serializeKbIds(kbIds), scopeKbIds, serializeKbIds(scopeKbIds), labelFilter);
    }

    /**
     * 权限前置校验（复用 {@code rag:quality:view}，与质量看板保持一致）。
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
                    "无权查看失败案例（缺少权限 " + PERM_QUALITY_VIEW + "）");
        }
        return loginUser;
    }

    /**
     * 知识库数据权限：管理员=全量（null）；其他角色=平台统一的可读知识库范围。
     *
     * @param loginUser 登录用户
     * @return 可读知识库ID列表；{@code null}=全量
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
     * 时间范围保护：倒置拒绝；含首尾超过 {@value #MAX_RANGE_DAYS} 天拒绝。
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
     * 状态枚举校验（空=全部）。
     *
     * @param status 原始状态
     * @return 归一化状态；空返回 null
     */
    private String normalizeStatus(String status) {
        if (status == null || status.isBlank()) {
            return null;
        }
        String normalized = status.trim().toLowerCase(Locale.ROOT);
        if (!STATUS_FAIL.equals(normalized) && !STATUS_PARTIAL_FAIL.equals(normalized)) {
            throw new BusinessException(ResultCode.PARAM_ERROR,
                    "检索状态仅支持 fail（全部失败）或 partial_fail（部分失败）");
        }
        return normalized;
    }

    /**
     * 反馈类型枚举校验（空=全部）。
     *
     * @param feedbackType 原始类型
     * @return 归一化类型；空返回 null
     */
    private String normalizeFeedbackType(String feedbackType) {
        if (feedbackType == null || feedbackType.isBlank()) {
            return null;
        }
        String normalized = feedbackType.trim().toLowerCase(Locale.ROOT);
        if (!RagMetricsConstant.FEEDBACK_LIKE.equals(normalized)
                && !RagMetricsConstant.FEEDBACK_DISLIKE.equals(normalized)) {
            throw new BusinessException(ResultCode.PARAM_ERROR,
                    "反馈类型仅支持 like（点赞）或 dislike（点踩）");
        }
        return normalized;
    }

    /**
     * 构造 query 关键词的 LIKE 模式：转义通配符后前后加 {@code %}。
     *
     * <p>转义 {@code \}、{@code %}、{@code _} 三个字符：否则用户输入的 {@code %} 会变成
     * "匹配任意内容"，既让筛选失真，也会退化成全表扫描。MySQL 的 LIKE 默认以反斜杠为转义符。</p>
     *
     * @param keyword 原始关键词
     * @return LIKE 模式；空返回 null
     */
    private String buildKeywordPattern(String keyword) {
        if (keyword == null || keyword.isBlank()) {
            return null;
        }
        String trimmed = keyword.trim();
        if (trimmed.length() > KEYWORD_MAX) {
            throw new BusinessException(ResultCode.PARAM_ERROR,
                    "query 关键词长度不能超过 " + KEYWORD_MAX + " 个字符");
        }
        String escaped = trimmed.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
        return "%" + escaped + "%";
    }

    /**
     * 知识库多选归一化（去空、去重、限长）。
     *
     * @param kbIds 原始列表
     * @return 归一化列表；空返回 null（=不限）
     */
    private List<Long> normalizeKbIds(List<Long> kbIds) {
        if (kbIds == null || kbIds.isEmpty()) {
            return null;
        }
        List<Long> normalized = kbIds.stream()
                .filter(Objects::nonNull)
                .filter(id -> id > 0)
                .distinct()
                .toList();
        if (normalized.isEmpty()) {
            return null;
        }
        if (normalized.size() > KB_IDS_MAX) {
            throw new BusinessException(ResultCode.PARAM_ERROR,
                    "知识库筛选最多选择 " + KB_IDS_MAX + " 个");
        }
        return normalized;
    }

    /**
     * 序列化为 JSON 数组（{@code null} 表示不加条件）。
     *
     * @param kbIds 知识库ID列表
     * @return JSON 字符串或 null
     */
    private String serializeKbIds(List<Long> kbIds) {
        if (kbIds == null) {
            return null;
        }
        if (kbIds.isEmpty()) {
            // 空范围返回 "[]" 而不是 null —— 绝不退化成"全量查询"
            return "[]";
        }
        try {
            return objectMapper.writeValueAsString(kbIds);
        } catch (Exception ex) {
            log.warn("【P3-11】知识库范围序列化失败（按无权限处理） | 原因={}", ex.getMessage());
            return "[]";
        }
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

    // ------------------------------------------------------------------
    // 内部：知识库名称解析与权限裁剪
    // ------------------------------------------------------------------

    /**
     * 补全预览行：解析知识库名称，并按调用者权限裁剪 {@code kbIds/kbNames}。
     *
     * @param rows 查询结果
     * @param ctx  上下文
     * @return 补全后的行
     */
    private List<RagFailureCaseVO> enrich(List<RagFailureCaseVO> rows, CaseContext ctx) {
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        // 先算出每行"可见的知识库ID"，再一次性批量取名称（避免 N 次回查）
        Map<Long, List<Long>> visibleByRow = new LinkedHashMap<>();
        Set<Long> allVisibleIds = new LinkedHashSet<>();
        for (RagFailureCaseVO row : rows) {
            List<Long> visible = visibleKbIds(row.getKbIdsJson(), ctx.scopeKbIds());
            visibleByRow.put(row.getId(), visible);
            allVisibleIds.addAll(visible);
        }
        Map<Long, String> names = resolveKbNames(allVisibleIds);
        for (RagFailureCaseVO row : rows) {
            List<Long> visible = visibleByRow.getOrDefault(row.getId(), List.of());
            row.setKbIds(visible);
            row.setKbNames(visible.stream().map(id -> names.getOrDefault(id, "知识库 " + id)).toList());
            row.setLabels(resolveLabels(row.getExtraJson(), row.getFeedbackType()));
        }
        return rows;
    }

    /**
     * 补全导出行（同样的权限裁剪与名称解析）。
     *
     * @param rows 查询结果
     * @param ctx  上下文
     * @return 补全后的行
     */
    private List<RagFailureCaseExportRowVO> enrichExport(List<RagFailureCaseExportRowVO> rows, CaseContext ctx) {
        if (rows.isEmpty()) {
            return rows;
        }
        for (RagFailureCaseExportRowVO row : rows) {
            row.setKbIds(visibleKbIds(row.getKbIdsJson(), ctx.scopeKbIds()));
        }
        Set<Long> allVisibleIds = new LinkedHashSet<>();
        for (RagFailureCaseExportRowVO row : rows) {
            allVisibleIds.addAll(row.getKbIds());
        }
        Map<Long, String> names = resolveKbNames(allVisibleIds);
        for (RagFailureCaseExportRowVO row : rows) {
            row.setKbNames(row.getKbIds().stream()
                    .map(id -> names.getOrDefault(id, "知识库 " + id)).toList());
            row.setLabels(resolveLabels(row.getExtraJson(), row.getFeedbackType()));
        }
        return rows;
    }

    /**
     * 权限裁剪：非管理员只保留可读范围内的知识库ID。
     *
     * <p>为什么必须裁剪而不是只依赖 SQL 过滤：一条多库检索历史的 {@code kb_ids} 可能同时包含
     * "有权"与"无权"的知识库，SQL 只保证行可见，若不裁剪字段，
     * 无权知识库的 <b>ID 与名称仍会出现在响应里</b>。</p>
     *
     * @param kbIdsJson 行内的 kb_ids JSON
     * @param scopeKbIds 可读范围（{@code null}=全量）
     * @return 可见的知识库ID
     */
    private List<Long> visibleKbIds(String kbIdsJson, List<Long> scopeKbIds) {
        List<Long> all = parseKbIds(kbIdsJson);
        if (scopeKbIds == null) {
            return all;
        }
        return all.stream().filter(scopeKbIds::contains).toList();
    }

    /**
     * 解析 kb_ids JSON 数组（脏数据按空列表处理，绝不让案例查询因一条坏记录失败）。
     *
     * @param kbIdsJson JSON 字符串
     * @return 知识库ID列表
     */
    private List<Long> parseKbIds(String kbIdsJson) {
        if (kbIdsJson == null || kbIdsJson.isBlank()) {
            return List.of();
        }
        try {
            List<Long> parsed = objectMapper.readValue(kbIdsJson, new TypeReference<List<Long>>() {
            });
            return parsed == null ? List.of() : parsed;
        } catch (Exception ex) {
            return List.of();
        }
    }

    /**
     * 批量解析知识库名称。
     *
     * @param kbIds 知识库ID集合（空则不查库）
     * @return id → name
     */
    private Map<Long, String> resolveKbNames(Set<Long> kbIds) {
        if (kbIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, String> names = new LinkedHashMap<>();
        try {
            for (Map<String, Object> row : caseMapper.selectKbNames(List.copyOf(kbIds))) {
                Object id = row.get("kbId");
                Object name = row.get("kbName");
                if (id instanceof Number number) {
                    names.put(number.longValue(), name == null ? null : String.valueOf(name));
                }
            }
        } catch (Exception ex) {
            log.warn("【P3-11】知识库名称解析失败（回退为ID展示） | 原因={}", ex.getMessage());
        }
        return names;
    }

    // ------------------------------------------------------------------
    // 内部：CSV 构建
    // ------------------------------------------------------------------

    /**
     * 构建 CSV 文本（UTF-8 BOM + 表头 + 数据行）。
     *
     * <p>列与需求逐项对应：query、知识库名称、知识库ID、检索状态、标签（P3-12）、反馈类型、用户评语、
     * 检索时间、chunk 摘要；<b>不含文档原文与用户隐私字段</b>。</p>
     *
     * <p>标签列输出<b>编码</b>（如 {@code no_chunk_retrieved | user_dislike}）而不是中文短名：
     * 导出文件通常用于制作测试集/做透视统计，编码稳定、可直接与接口筛选参数对齐；
     * 中文短名由前端字典接口渲染。</p>
     *
     * @param rows 导出行
     * @return CSV 文本
     */
    private String buildCsv(List<RagFailureCaseExportRowVO> rows) {
        StringBuilder sb = new StringBuilder("\uFEFF"); // UTF-8 BOM，Excel 识别中文
        sb.append("query,知识库名称,知识库ID,检索状态,标签,反馈类型,用户评语,检索时间,chunk摘要\n");
        for (RagFailureCaseExportRowVO row : rows) {
            sb.append(csv(row.getQueryText())).append(',')
                    .append(csv(String.join(CSV_LIST_SEPARATOR, row.getKbNames() == null
                            ? List.of() : row.getKbNames()))).append(',')
                    .append(csv(row.getKbIds() == null ? "" : row.getKbIds().stream()
                            .map(String::valueOf).reduce((a, b) -> a + CSV_LIST_SEPARATOR + b).orElse("")))
                    .append(',')
                    .append(csv(row.getStatus())).append(',')
                    .append(csv(row.getLabels() == null ? "" : String.join(CSV_LIST_SEPARATOR, row.getLabels())))
                    .append(',')
                    .append(csv(row.getFeedbackType())).append(',')
                    .append(csv(row.getFeedbackComment())).append(',')
                    .append(csv(row.getCreateTime() == null ? null : row.getCreateTime().format(TIME_FORMAT)))
                    .append(',')
                    .append(csv(row.getChunkSummary())).append('\n');
        }
        return sb.toString();
    }

    /**
     * CSV 字段转义（与审计导出同一口径：逗号/引号/换行）。
     *
     * @param value 原值
     * @return 转义后的字段
     */
    private String csv(Object value) {
        if (value == null) {
            return "";
        }
        String text = String.valueOf(value).replace("\r", " ").replace("\n", " ");
        if (text.contains(",") || text.contains("\"")) {
            return '"' + text.replace("\"", "\"\"") + '"';
        }
        return text;
    }

    // ------------------------------------------------------------------
    // 【P3-12】标签：筛选条件构建 / 读时标签解析 / 字典
    // ------------------------------------------------------------------

    /**
     * 构建标签筛选条件（编码 → Mapper 用的不可变条件对象）。
     *
     * <p><b>未知编码直接报错，不静默忽略</b>：静默忽略会让用户以为标签筛选生效了，
     * 实际拿到的是全量案例，据此做出的 BadCase 分析结论是错的。空数组/全空白视为"不限标签"。</p>
     *
     * @param labels 标签编码（可空）
     * @return 标签筛选条件（永不为 {@code null}）
     */
    private RagLabelFilter buildLabelFilter(List<String> labels) {
        if (labels == null || labels.isEmpty()) {
            return RagLabelFilter.none();
        }
        if (labels.size() > LABELS_MAX) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "标签筛选最多 " + LABELS_MAX + " 个");
        }
        List<RagCaseLabel> parsed = new ArrayList<>(labels.size());
        for (String raw : labels) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            RagCaseLabel label = RagCaseLabel.fromCode(raw);
            if (label == null) {
                throw new BusinessException(ResultCode.PARAM_ERROR, "不支持的标签：" + raw
                        + "（可选：" + String.join(" / ", RagCaseLabel.allCodes()) + "）");
            }
            if (!parsed.contains(label)) {
                parsed.add(label);
            }
        }
        return RagLabelFilter.of(parsed);
    }

    /**
     * 解析一行案例的标签：<b>落库标签 ∪ 派生标签</b>，按枚举声明顺序输出编码。
     *
     * <p>{@code user_dislike} 由反馈表实时派生、不落库：用户可以在检索完成之后才点踩，
     * 也可能取消点踩，落库会导致标签与事实长期不一致。</p>
     *
     * @param extraJson    {@code extra_json} 原文（可空）
     * @param feedbackType 关联的最新反馈类型（可空）
     * @return 标签编码列表（可能为空列表，不会是 {@code null}）
     */
    private List<String> resolveLabels(String extraJson, String feedbackType) {
        List<RagCaseLabel> labels = new ArrayList<>(RagCaseLabelCodec.parse(objectMapper, extraJson));
        if (RagMetricsConstant.FEEDBACK_DISLIKE.equalsIgnoreCase(feedbackType)
                && !labels.contains(RagCaseLabel.USER_DISLIKE)) {
            labels.add(RagCaseLabel.USER_DISLIKE);
        }
        if (labels.isEmpty()) {
            return List.of();
        }
        return labels.stream()
                .sorted(Comparator.comparingInt(label -> label.ordinal()))
                .map(RagCaseLabel::getCode)
                .toList();
    }

    /**
     * 标签字典（前端标签多选框与标签列渲染用）。
     *
     * <p>只做权限校验，不需要时间范围，也不查任何业务表——字典完全由枚举定义，
     * 保证"前端看到的可选标签"与"后端能识别的标签"永远一致。</p>
     *
     * @return 标签字典（按枚举声明顺序）
     */
    public List<RagCaseLabelVO> labelDictionary() {
        requirePermission();
        return Arrays.stream(RagCaseLabel.values())
                .map(label -> RagCaseLabelVO.builder()
                        .code(label.getCode())
                        .label(label.getLabel())
                        .description(label.getDescription())
                        .derived(label == RagCaseLabel.USER_DISLIKE)
                        .build())
                .toList();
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
     * 查询上下文。
     *
     * @param start           起始时间
     * @param end             结束时间
     * @param status          状态筛选（可空）
     * @param feedbackType    反馈类型筛选（可空）
     * @param keywordPattern  关键词 LIKE 模式（可空）
     * @param kbIds           勾选的知识库（可空=不限）
     * @param kbIdsJson       勾选知识库 JSON（可空）
     * @param scopeKbIds      可读知识库范围（{@code null}=全量）
     * @param scopeKbIdsJson  可读知识库范围 JSON（{@code null}=全量）
     * @param labelFilter     【P3-12】标签筛选条件（{@code null}/空=不限标签）
     * @author 企业智能知识库项目组
     */
    private record CaseContext(LocalDateTime start, LocalDateTime end, String status, String feedbackType,
                               String keywordPattern, List<Long> kbIds, String kbIdsJson,
                               List<Long> scopeKbIds, String scopeKbIdsJson, RagLabelFilter labelFilter) {

        /**
         * 可读知识库范围是否为空（非管理员且无可读知识库 → 直接返回空结果，不发起 SQL）。
         *
         * @return true=空范围
         */
        boolean emptyScope() {
            return scopeKbIds != null && scopeKbIds.isEmpty();
        }
    }
}
