package com.enterprise.kb.rag.service;

import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.knowledgebase.service.KbMembershipService;
import com.enterprise.kb.rag.dto.RagQueryExportItemVO;
import com.enterprise.kb.rag.dto.RagQueryExportQuery;
import com.enterprise.kb.rag.export.RagQueryExportProperties;
import com.enterprise.kb.rag.mapper.RagQueryExportMapper;
import com.enterprise.kb.rag.trace.RagSlowQueryProperties;
import com.enterprise.kb.rag.trace.RagSlowThresholdStore;
import com.enterprise.kb.common.security.LoginUser;
import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.common.web.TraceIdFilter;
import com.enterprise.kb.rag.dto.RagQueryExportSubmitRequest;
import com.enterprise.kb.rag.dto.RagQueryExportTaskResponse;
import com.enterprise.kb.rag.export.RagExportMetadata;
import com.enterprise.kb.rag.export.RagExportStorage;
import com.enterprise.kb.rag.export.RagExportStore;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import java.util.StringJoiner;
import java.util.UUID;

/**
 * 【P3-15】检索历史导出/管理端查询服务。
 *
 * <p><b>数据权限（本类的核心）</b>：</p>
 * <ul>
 *     <li>管理员（{@code ROLE_ADMIN}）：可按任意 {@code userId} 筛选，知识库不限；</li>
 *     <li>普通用户：<b>强制</b>只看自己发起的检索，且 {@code kb_ids} 必须与
 *         {@link KbMembershipService#listAccessibleKbIds} 有交集——越权记录<b>只过滤、不报错</b>
 *         （报错会让人能通过"是否报错"探测别人记录是否存在）。</li>
 * </ul>
 *
 * <p><b>慢查询标记</b>：读时派生 {@code elapsed_ms > 生效阈值}，与 P3-14 判定口径一致；
 * 阈值来源：单知识库筛选且存在 Redis 覆盖时用覆盖值，否则用全局
 * {@code kb.rag.slow.threshold-ms}。不落库、不改表结构。</p>
 *
 * <p><b>索引</b>：时间范围恒非空 → {@code idx_rag_history_create_time}；
 * 带 userId 时 {@code idx_rag_history_user_time} 可选。已用 5000 行探针 EXPLAIN 取证。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class RagQueryExportService {

    /** 分页单页上限 */
    public static final long PAGE_SIZE_MAX = 100L;

    /** 知识库多选上限（避免超长 JSON 条件） */
    public static final int KB_IDS_MAX = 50;

    /** 反馈类型：点赞 */
    public static final String FEEDBACK_LIKE = "like";

    /** 反馈类型：点踩 */
    public static final String FEEDBACK_DISLIKE = "dislike";

    /** 管理员角色码（与 P3-11/P3-12 同口径） */
    private static final String ROLE_ADMIN = "ROLE_ADMIN";

    /** 导出 CSV 的表头（列顺序即脱敏口径：不含原始切片文本、用户ID为掩码） */
    private static final String CSV_HEADER = "查询时间,用户,查询文本,知识库名称,知识库ID,检索模式,检索状态,"
            + "召回分片数,耗时(毫秒),是否慢查询,反馈类型,反馈评语";

    /** CSV 多值列分隔符 */
    private static final String CSV_LIST_SEPARATOR = " | ";

    /** 导出文件名/CSV 内的时间格式 */
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 对象键按天分目录，便于人工排查 */
    private static final DateTimeFormatter OBJECT_DATE_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd");

    /** 导出文件名时间戳 */
    private static final DateTimeFormatter FILE_TIME_FORMAT = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    private final RagQueryExportMapper exportMapper;

    private final KbMembershipService kbMembershipService;

    private final RagQueryExportProperties properties;

    private final RagSlowQueryProperties slowProperties;

    private final RagSlowThresholdStore slowThresholdStore;

    private final RagExportStorage exportStorage;

    private final RagExportStore exportStore;

    private final ObjectMapper objectMapper;

    public RagQueryExportService(RagQueryExportMapper exportMapper,
                                 KbMembershipService kbMembershipService,
                                 RagQueryExportProperties properties,
                                 RagSlowQueryProperties slowProperties,
                                 RagSlowThresholdStore slowThresholdStore,
                                 RagExportStorage exportStorage,
                                 RagExportStore exportStore,
                                 ObjectMapper objectMapper) {
        this.exportMapper = exportMapper;
        this.kbMembershipService = kbMembershipService;
        this.properties = properties;
        this.slowProperties = slowProperties;
        this.slowThresholdStore = slowThresholdStore;
        this.exportStorage = exportStorage;
        this.exportStore = exportStore;
        this.objectMapper = objectMapper;
    }

    /**
     * 管理端分页查询（复用 {@code monitor:view} 权限，控制器上做方法级鉴权）。
     *
     * @param query 查询条件
     * @return 分页结果（创建时间倒序）
     */
    public PageResult<RagQueryExportItemVO> page(RagQueryExportQuery query) {
        LoginUser loginUser = requireLogin();
        RagQueryExportQuery condition = query == null ? new RagQueryExportQuery() : query;
        FilterContext ctx = prepare(loginUser, condition.getStartTime(), condition.getEndTime(),
                condition.getKbIds(), condition.getFeedbackType(), condition.getSlowOnly(),
                condition.getUserId());

        long pageNo = validatePageNo(condition.getCurrent());
        long pageSize = validatePageSize(condition.getSize());
        if (ctx.emptyScope()) {
            return new PageResult<>(List.of(), 0L, pageNo, pageSize);
        }

        long total = exportMapper.countPage(ctx.start(), ctx.end(), ctx.userId(), ctx.kbIdsJson(),
                ctx.scopeKbIdsJson(), ctx.feedbackType(), ctx.slowThresholdMs());
        if (total <= 0) {
            return new PageResult<>(List.of(), 0L, pageNo, pageSize);
        }
        List<RagQueryExportItemVO> rows = exportMapper.selectPage(ctx.start(), ctx.end(), ctx.userId(),
                ctx.kbIdsJson(), ctx.scopeKbIdsJson(), ctx.feedbackType(), ctx.slowThresholdMs(),
                (pageNo - 1) * pageSize, pageSize);
        enrich(rows, ctx.slowThresholdMs());
        return new PageResult<>(rows, total, pageNo, pageSize);
    }

    /**
     * 生成 CSV 导出文件（同步生成 + 上传独立导出桶 + 元信息写 Redis）。
     *
     * <p>同步而非异步：单次上限 {@code kb.rag.export.max-rows}（默认 1000）行，
     * 1000 行 CSV 在百 KB 量级，异步任务会引入状态机与轮询接口，收益不抵复杂度。</p>
     *
     * @param request 导出筛选条件（不含分页）
     * @return 导出任务（含 exportId 与下载地址，不暴露对象存储地址）
     */
    public RagQueryExportTaskResponse submitExport(RagQueryExportSubmitRequest request) {
        LoginUser loginUser = requireLogin();
        if (!properties.isEnabled()) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "导出功能未启用");
        }
        RagQueryExportSubmitRequest condition = request == null ? new RagQueryExportSubmitRequest() : request;
        FilterContext ctx = prepare(loginUser, condition.getStartTime(), condition.getEndTime(),
                condition.getKbIds(), condition.getFeedbackType(), condition.getSlowOnly(),
                condition.getUserId());
        if (ctx.emptyScope()) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "当前账号没有可访问的知识库，导出无数据范围");
        }

        int maxRows = Math.max(1, properties.getMaxRows());
        List<RagQueryExportItemVO> rows = exportMapper.selectExportRows(ctx.start(), ctx.end(), ctx.userId(),
                ctx.kbIdsJson(), ctx.scopeKbIdsJson(), ctx.feedbackType(), ctx.slowThresholdMs(), maxRows + 1L);
        if (rows.size() > maxRows) {
            throw new BusinessException(ResultCode.PARAM_ERROR,
                    "匹配记录超过单次导出上限 " + maxRows + " 条，请缩小时间范围或增加筛选条件（如指定知识库、状态、反馈类型）");
        }
        enrich(rows, ctx.slowThresholdMs());

        String exportId = newExportId();
        String fileName = buildFileName();
        String objectKey = LocalDateTime.now().format(OBJECT_DATE_FORMAT) + "/" + exportId + ".csv";
        byte[] content = buildCsv(rows).getBytes(StandardCharsets.UTF_8);

        LocalDateTime createdAt = LocalDateTime.now().withNano(0);
        LocalDateTime expiresAt = createdAt.plusHours(Math.max(1, properties.getRetentionHours()));
        try {
            exportStorage.upload(objectKey, content, "text/csv; charset=UTF-8");
            exportStore.save(RagExportMetadata.builder()
                    .exportId(exportId)
                    .userId(loginUser.getUserId())
                    .fileName(fileName)
                    .objectKey(objectKey)
                    .rowCount(rows.size())
                    .byteSize((long) content.length)
                    .createdAt(createdAt)
                    .expiresAt(expiresAt)
                    .build(), Duration.ofHours(Math.max(1, properties.getRetentionHours())
                    + RagExportStore.META_GRACE_HOURS));
        } catch (RuntimeException ex) {
            log.error("【P3-15】导出生成失败 | userId={} | rows={} | 原因={}",
                    loginUser.getUserId(), rows.size(), ex.getMessage());
            throw new BusinessException(ResultCode.SYSTEM_ERROR, "导出文件生成失败，请稍后重试");
        }

        return RagQueryExportTaskResponse.builder()
                .exportId(exportId)
                .fileName(fileName)
                .rowCount(rows.size())
                .byteSize((long) content.length)
                .createdAt(createdAt)
                .expiresAt(expiresAt)
                .downloadUrl("/api/rag/query-export/" + exportId + "/download")
                .build();
    }

    /**
     * 下载导出文件：先校验归属与过期，再取对象内容。
     *
     * <p>校验顺序是刻意的——<b>先归属后过期</b>：否则别人可以通过
     * "已过期 / 不存在" 的差异探测某个 exportId 是否存在。</p>
     *
     * @param exportId 导出任务ID
     * @return 文件（文件名 + 内容）
     */
    public ExportFile download(String exportId) {
        LoginUser loginUser = requireLogin();
        String id = exportId == null ? "" : exportId.trim();
        if (id.isEmpty()) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "导出标识不能为空");
        }
        RagExportMetadata metadata = exportStore.find(id)
                .orElseThrow(() -> new BusinessException(ResultCode.RAG_EXPORT_NOT_FOUND));
        boolean owner = Objects.equals(metadata.getUserId(), loginUser.getUserId());
        if (!owner && !isAdmin(loginUser)) {
            throw new BusinessException(ResultCode.RAG_EXPORT_FORBIDDEN);
        }
        if (metadata.expiredAt(LocalDateTime.now())) {
            throw new BusinessException(ResultCode.RAG_EXPORT_EXPIRED);
        }
        byte[] content;
        try {
            content = exportStorage.download(metadata.getObjectKey());
        } catch (RuntimeException ex) {
            // 对象已被清理但元信息还在宽限期：对调用方等价于"过期"，不暴露存储层细节
            log.warn("【P3-15】导出对象读取失败（按过期处理） | exportId={} | key={} | 原因={}",
                    id, metadata.getObjectKey(), ex.getMessage());
            throw new BusinessException(ResultCode.RAG_EXPORT_EXPIRED);
        }
        return new ExportFile(metadata.getFileName(), content);
    }

    /**
     * 下载结果（控制器只负责写响应头与流）。
     *
     * @param fileName 文件名
     * @param content  文件内容
     */
    public record ExportFile(String fileName, byte[] content) {
    }

    /**
     * 组装筛选上下文：时间默认值与跨度校验、多库归一、反馈类型白名单、权限收窄、慢查询阈值解析。
     *
     * @param loginUser     登录用户
     * @param startTime     时间起（可空）
     * @param endTime       时间止（可空）
     * @param kbIds         知识库ID多选（可空）
     * @param feedbackType  反馈类型（可空）
     * @param slowOnly      是否只看慢查询（可空=false）
     * @param requestedUser 请求指定的用户ID（仅管理员生效）
     * @return 筛选上下文
     */
    private FilterContext prepare(LoginUser loginUser,
                                  LocalDateTime startTime,
                                  LocalDateTime endTime,
                                  List<Long> kbIds,
                                  String feedbackType,
                                  Boolean slowOnly,
                                  Long requestedUser) {
        LocalDateTime end = endTime == null ? LocalDateTime.now().withNano(0) : endTime;
        LocalDateTime start = startTime == null
                ? end.minusDays(Math.max(0, properties.getDefaultRangeDays() - 1L))
                : startTime;
        validateRange(start, end);

        List<Long> normalizedKbIds = normalizeKbIds(kbIds);
        String feedback = normalizeFeedbackType(feedbackType);
        List<Long> scopeKbIds = resolveKbScope(loginUser);
        Long userFilter = isAdmin(loginUser) ? requestedUser : loginUser.getUserId();

        Long slowThresholdMs = Boolean.TRUE.equals(slowOnly) ? resolveSlowThreshold(normalizedKbIds) : null;

        return new FilterContext(start, end, userFilter,
                serializeIds(normalizedKbIds),
                scopeKbIds == null ? null : serializeIds(scopeKbIds),
                feedback, slowThresholdMs,
                scopeKbIds != null && scopeKbIds.isEmpty());
    }

    /**
     * 回填知识库ID列表、慢查询标记与阈值。
     *
     * @param rows           行（就地修改）
     * @param slowThreshold  本次查询使用的阈值（空=未启用慢查询筛选，但仍会回填标记）
     */
    private void enrich(List<RagQueryExportItemVO> rows, Long slowThreshold) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        long threshold = slowThreshold == null ? resolveSlowThreshold(null) : slowThreshold;
        for (RagQueryExportItemVO row : rows) {
            row.setKbIds(parseIds(row.getKbIdsJson()));
            row.setSlowThresholdMs(threshold);
            row.setSlowFlag(row.getElapsedMs() != null && row.getElapsedMs() > threshold);
        }
    }

    /**
     * 生成 CSV 文本（BOM + 表头 + 数据行）。
     *
     * <p><b>脱敏口径</b>：用户ID输出掩码（首尾各留一位）；查询文本按
     * {@code kb.rag.export.query-max-length} 二次截断；<b>不输出切片正文与 chunkSummary</b>
     * （只给召回分片数），避免导出件把检索内部细节带出系统。</p>
     *
     * @param rows 导出行
     * @return CSV 文本（不含字节编码）
     */
    private String buildCsv(List<RagQueryExportItemVO> rows) {
        StringBuilder sb = new StringBuilder("\uFEFF").append(CSV_HEADER).append('\n');
        Map<Long, String> kbNames = resolveKbNames(rows);
        for (RagQueryExportItemVO row : rows) {
            sb.append(csv(row.getCreateTime() == null ? "" : row.getCreateTime().format(TIME_FORMAT))).append(',')
                    .append(csv(maskUserId(row.getUserId()))).append(',')
                    .append(csv(truncateQuery(row.getQueryText()))).append(',')
                    .append(csv(joinKbNames(row.getKbIds(), kbNames))).append(',')
                    .append(csv(joinIds(row.getKbIds()))).append(',')
                    .append(csv(row.getSearchMode())).append(',')
                    .append(csv(row.getStatus())).append(',')
                    .append(csv(row.getChunkCount())).append(',')
                    .append(csv(row.getElapsedMs())).append(',')
                    .append(Boolean.TRUE.equals(row.getSlowFlag()) ? "是" : "否").append(',')
                    .append(csv(row.getFeedbackType())).append(',')
                    .append(csv(row.getFeedbackComment())).append('\n');
        }
        return sb.toString();
    }

    /**
     * 批量取名（一次 IN 查询；库被删除或超出权限范围时名称缺失，但ID仍保留）。
     *
     * @param rows 导出行
     * @return kbId → 名称
     */
    private Map<Long, String> resolveKbNames(List<RagQueryExportItemVO> rows) {
        Set<Long> ids = new LinkedHashSet<>();
        for (RagQueryExportItemVO row : rows) {
            if (row.getKbIds() != null) {
                ids.addAll(row.getKbIds());
            }
        }
        if (ids.isEmpty()) {
            return Map.of();
        }
        List<Map<String, Object>> raw = exportMapper.selectKbNames(new ArrayList<>(ids));
        java.util.HashMap<Long, String> names = new java.util.HashMap<>();
        for (Map<String, Object> item : raw) {
            Object id = item.get("kbId");
            Object name = item.get("kbName");
            if (id instanceof Number number && name != null) {
                names.put(number.longValue(), String.valueOf(name));
            }
        }
        return names;
    }

    private String joinKbNames(List<Long> kbIds, Map<Long, String> names) {
        if (kbIds == null || kbIds.isEmpty()) {
            return "";
        }
        StringJoiner joiner = new StringJoiner(CSV_LIST_SEPARATOR);
        for (Long kbId : kbIds) {
            String name = names.get(kbId);
            joiner.add(name == null || name.isBlank() ? String.valueOf(kbId) : name);
        }
        return joiner.toString();
    }

    private String joinIds(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return "";
        }
        StringJoiner joiner = new StringJoiner(CSV_LIST_SEPARATOR);
        for (Long id : ids) {
            joiner.add(String.valueOf(id));
        }
        return joiner.toString();
    }

    /**
     * 用户ID掩码：保留首尾各一位，长度不足 4 位时整体掩码。
     *
     * @param userId 用户ID
     * @return 掩码字符串（空值返回空串）
     */
    private String maskUserId(Long userId) {
        if (userId == null) {
            return "";
        }
        String text = String.valueOf(userId);
        if (text.length() <= 3) {
            return "***";
        }
        return text.charAt(0) + "***" + text.charAt(text.length() - 1);
    }

    private String truncateQuery(String query) {
        if (query == null) {
            return "";
        }
        int max = Math.max(1, properties.getQueryMaxLength());
        return query.length() <= max ? query : query.substring(0, max) + "…";
    }

    /**
     * 单个 CSV 字段转义：去换行、含逗号或引号时加引号并双写引号（与 P3-11 导出同口径）。
     *
     * @param value 字段值
     * @return 转义后的字段
     */
    private String csv(Object value) {
        if (value == null) {
            return "";
        }
        String text = String.valueOf(value).replace('\r', ' ').replace('\n', ' ');
        if (text.contains(",") || text.contains("\"")) {
            return "\"" + text.replace("\"", "\"\"") + "\"";
        }
        return text;
    }

    /**
     * 文件名：{@code rag-query-history-<trace前缀>-<yyyyMMddHHmmss>.csv}。
     *
     * <p>带 trace 前缀是为了让"用户下载的文件"能和当日日志里的链路对上。</p>
     *
     * @return 文件名
     */
    private String buildFileName() {
        String traceId = MDC.get(TraceIdFilter.TRACE_ID);
        String prefix = traceId == null || traceId.isBlank()
                ? newExportId().substring(0, Math.max(1, properties.getFileNameTraceLength()))
                : traceId.substring(0, Math.min(traceId.length(), Math.max(1, properties.getFileNameTraceLength())));
        return "rag-query-history-" + prefix + "-" + LocalDateTime.now().format(FILE_TIME_FORMAT) + ".csv";
    }

    /**
     * 导出ID：无横线 UUID（32 位，作为下载凭据，不可枚举）。
     *
     * @return 导出ID
     */
    private String newExportId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    /**
     * 解析一次查询实际使用的慢查询阈值：单库筛选优先取该库覆盖值，否则全局阈值。
     *
     * @param kbIds 归一后的知识库ID（可空）
     * @return 阈值（毫秒）
     */
    private long resolveSlowThreshold(List<Long> kbIds) {
        if (kbIds != null && kbIds.size() == 1) {
            OptionalLong override = slowThresholdStore.get(kbIds.get(0));
            if (override.isPresent()) {
                return override.getAsLong();
            }
        }
        return slowProperties.getThresholdMs();
    }

    /**
     * 归一知识库ID：去空去重保序，超过上限拒绝。
     *
     * @param kbIds 原始列表
     * @return 归一列表（空=不限）
     */
    private List<Long> normalizeKbIds(List<Long> kbIds) {
        if (kbIds == null || kbIds.isEmpty()) {
            return List.of();
        }
        Set<Long> distinct = new LinkedHashSet<>();
        for (Long id : kbIds) {
            if (id != null) {
                distinct.add(id);
            }
        }
        if (distinct.size() > KB_IDS_MAX) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "知识库筛选最多 " + KB_IDS_MAX + " 个");
        }
        return new ArrayList<>(distinct);
    }

    /**
     * 反馈类型白名单校验（空=不限；非法值拒绝而不是静默忽略）。
     *
     * @param feedbackType 原始值
     * @return 归一值（可空）
     */
    private String normalizeFeedbackType(String feedbackType) {
        if (feedbackType == null || feedbackType.isBlank()) {
            return null;
        }
        String value = feedbackType.trim().toLowerCase();
        if (!FEEDBACK_LIKE.equals(value) && !FEEDBACK_DISLIKE.equals(value)) {
            throw new BusinessException(ResultCode.PARAM_ERROR,
                    "反馈类型只支持 like 或 dislike（当前：" + feedbackType + "）");
        }
        return value;
    }

    /**
     * 解析知识库数据权限：管理员返回 {@code null}（不限），普通用户返回可读库列表。
     *
     * @param loginUser 登录用户
     * @return 可读知识库ID（{@code null}=不限）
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
     * 时间范围校验：倒置或超过 {@code kb.rag.export.max-range-days} 天统一 10001。
     *
     * @param start 起
     * @param end   止
     */
    private void validateRange(LocalDateTime start, LocalDateTime end) {
        if (start.isAfter(end)) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "开始时间不能晚于结束时间");
        }
        long days = Duration.between(start, end).toDays();
        if (days > properties.getMaxRangeDays()) {
            throw new BusinessException(ResultCode.PARAM_ERROR,
                    "查询跨度不能超过 " + properties.getMaxRangeDays() + " 天，请缩小时间范围");
        }
    }

    /**
     * 页码校验。
     *
     * @param current 页码
     * @return 页码
     */
    private long validatePageNo(Long current) {
        long pageNo = current == null ? 1L : current;
        if (pageNo < 1) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "页码必须从 1 开始");
        }
        return pageNo;
    }

    /**
     * 每页条数校验（1~{@value #PAGE_SIZE_MAX}）。
     *
     * @param size 每页条数
     * @return 条数
     */
    private long validatePageSize(Long size) {
        long pageSize = size == null ? 10L : size;
        if (pageSize < 1 || pageSize > PAGE_SIZE_MAX) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "每页条数需在 1~" + PAGE_SIZE_MAX + " 之间");
        }
        return pageSize;
    }

    /**
     * 序列化 ID 列表为 JSON 数组字符串（空列表返回 {@code null}，表示 SQL 不追加该条件）。
     *
     * @param ids ID 列表
     * @return JSON 数组字符串或 null
     */
    private String serializeIds(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(ids);
        } catch (Exception ex) {
            log.warn("【P3-15】序列化 ID 列表失败：size={} | {}", ids.size(), ex.toString());
            return null;
        }
    }

    /**
     * 解析 JSON 数组字符串为 ID 列表（脏数据按空列表处理）。
     *
     * @param json JSON 字符串
     * @return ID 列表
     */
    private List<Long> parseIds(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<Long>>() {
            });
        } catch (Exception ex) {
            return List.of();
        }
    }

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
     * 是否管理员。
     *
     * @param loginUser 登录用户
     * @return true=管理员
     */
    private boolean isAdmin(LoginUser loginUser) {
        return loginUser != null && loginUser.getRoleCodes() != null
                && loginUser.getRoleCodes().contains(ROLE_ADMIN);
    }

    /**
     * 筛选上下文（{@code emptyScope=true} 表示普通用户没有任何可读知识库，直接返回空页，不发 SQL）。
     *
     * @param start           时间起
     * @param end             时间止
     * @param userId          用户过滤（null=不限）
     * @param kbIdsJson       知识库 JSON（null=不限）
     * @param scopeKbIdsJson  可读知识库 JSON（null=不限）
     * @param feedbackType    反馈类型（null=不限）
     * @param slowThresholdMs 慢查询阈值（null=不筛慢查询）
     * @param emptyScope      可读知识库为空
     */
    private record FilterContext(LocalDateTime start, LocalDateTime end, Long userId,
                                 String kbIdsJson, String scopeKbIdsJson, String feedbackType,
                                 Long slowThresholdMs, boolean emptyScope) {
    }
}
