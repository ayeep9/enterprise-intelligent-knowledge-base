package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import com.enterprise.kb.rag.caching.layer.pubsub.RagCachePubSubInstance;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.redis.RagRedisTimeoutException;
import com.enterprise.kb.rag.redis.RagRedisTimeoutWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import com.enterprise.kb.common.trace.TraceContext;

/**
 * 【P3-34】预热实例快照的 Redis 报表存储。
 *
 * <p>存储模型（不建表、不引入 MQ）：</p>
 * <pre>
 *   报表主体：Hash   key = {reportHashPrefix}:{cmdId}
 *                    field = instanceId
 *                    value = WarmupInstanceReport JSON
 *   时间索引：ZSet   key = {reportHashPrefix}:index:{kbId}
 *                    member = cmdId, score = submitTime
 * </pre>
 *
 * <p>两类 key 都设置 TTL，过期即自动消失——报表只用于<b>短期观测</b>，不做长期审计。</p>
 *
 * <p>写入在独立的单线程池里串行执行：</p>
 * <ul>
 *   <li>上报线程没有请求上下文，拿不到 P3-25 的请求级写 Pipeline，因此这里用单线程串行化
 *       代替"批量合并"，避免并发写把连接池打满；</li>
 *   <li>所有 Redis 调用都包在 P3-23 统一超时包装里，Redis 变慢时最多等一个超时窗口；</li>
 *   <li>任何异常只记 WARN + 埋点，<b>绝不影响预热主流程</b>。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class RagWarmupReportService {

    /** 上报线程名前缀。 */
    private static final String REPORT_THREAD = "rag-warmup-report-";

    /** 上报队列容量：报表是"尽力而为"，塞满就直接丢弃。 */
    private static final int REPORT_QUEUE_CAPACITY = 512;

    /** 列表查询最多返回多少条指令。 */
    private static final int MAX_LIST_SIZE = 50;

    /** 列表查询默认回看天数。 */
    private static final int DEFAULT_LIST_DAYS = 7;

    /** 列表查询最大回看天数。 */
    private static final int MAX_LIST_DAYS = 30;

    /** 查询状态。 */
    public static final String QUERY_SUCCESS = "success";

    /** 查询状态：无数据。 */
    public static final String QUERY_NOTFOUND = "notfound";

    /** 查询状态：异常。 */
    public static final String QUERY_ERROR = "error";

    private final RagCacheWarmupClusterConfigService configService;

    private final StringRedisTemplate redisTemplate;

    private final ObjectMapper objectMapper;

    private final RagCachePubSubInstance instance;

    @Autowired(required = false)
    private RagRetrievalMetrics metrics;

    @Autowired(required = false)
    private RagRedisTimeoutWrapper timeoutWrapper;

    private final AtomicLong savedCount = new AtomicLong();

    private final AtomicLong saveFailCount = new AtomicLong();

    private final AtomicLong droppedCount = new AtomicLong();

    private final AtomicLong queryCount = new AtomicLong();

    private final AtomicLong queryNotFoundCount = new AtomicLong();

    private final AtomicLong queryErrorCount = new AtomicLong();

    private volatile ThreadPoolExecutor reportPool;

    private static final AtomicLong REPORT_THREAD_SEQ = new AtomicLong();

    /** 【P3-42】purge 单批默认条数。 */
    private static final int PURGE_DEFAULT_LIMIT = 200;

    /** 【P3-42】purge 单批上限（防止一次删太多把 Redis 打满）。 */
    private static final int PURGE_MAX_LIMIT = 1000;

    /** 【P3-42】SCAN 兜底最多扫几轮游标，避免无限循环。 */
    private static final int PURGE_SCAN_MAX_ROUNDS = 3;

    /** 【P3-42】SCAN 每轮 COUNT。 */
    private static final int PURGE_SCAN_COUNT = 100;

    /** 【P3-42】清理结果状态。 */
    public static final String PURGE_DELETED = "deleted";

    /** 【P3-42】清理结果状态：索引已不存在但 hash 仍被删掉。 */
    public static final String PURGE_SKIPPED = "skipped";

    /** 【P3-42】清理结果状态：删除失败。 */
    public static final String PURGE_FAILED = "failed";

    /** 【P3-43】循环分批清理的硬上限（不开放配置，防止死循环/长时间占用请求线程）。 */
    public static final int MAX_PURGE_ROUND = 10;

    /**
     * 【P3-43】当前线程是否处于"循环批量"模式。
     *
     * <p>只影响埋点标签 {@code purge_loop}，不参与任何删除判定；单轮调用（含懒触发）
     * 永远是 false。用 ThreadLocal 而不是方法参数，是为了让 P3-42 的单轮实现体
     * <b>一行不改</b>就能拿到正确标签。</p>
     */
    private static final ThreadLocal<Boolean> PURGE_LOOP = new ThreadLocal<>();

    /** 【P3-42】懒触发上次执行时刻（毫秒）。 */
    private final AtomicLong lastPurgeAt = new AtomicLong(0L);

    /** 【P3-42】懒触发 CAS 抢占位：同一时刻只允许一个线程执行回收。 */
    private final AtomicBoolean purgeRunning = new AtomicBoolean(false);

    /** 【P3-42】最近一次回收后估算的剩余报表条数（供 Gauge 读取）。 */
    private final AtomicLong purgeRemaining = new AtomicLong(0L);

    /** 【P3-42】最近一次回收删除条数。 */
    private final AtomicLong purgeDeletedCount = new AtomicLong(0L);

    /** 【P3-42】懒触发真正抢到执行权的次数（并发/CAS 语义的可观测证据）。 */
    private final AtomicLong lazyPurgeRunCount = new AtomicLong(0L);

    /** 【P3-42】purge 配置（自动回收开关 / 周期 / 保留天数）。 */
    @Autowired(required = false)
    private RagWarmupReportPurgeProperties purgeProperties;

    public RagWarmupReportService(RagCacheWarmupClusterConfigService configService,
                                  StringRedisTemplate redisTemplate,
                                  ObjectMapper objectMapper,
                                  RagCachePubSubInstance instance) {
        this.configService = configService;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.instance = instance;
    }

    /**
     * 报表上报是否开启。
     *
     * @return true=开启
     */
    public boolean enabled() {
        try {
            return configService.current().reportEnable();
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /**
     * 当前实例标识（报表的 Hash field）。
     *
     * @return 实例 ID
     */
    public String instanceId() {
        return instance == null ? "unknown" : instance.instanceId();
    }

    /**
     * 异步保存一条实例快照（失败只告警，不抛异常）。
     *
     * @param report 实例快照
     */
    public void saveInstanceReport(WarmupInstanceReport report) {
        if (report == null || report.cmdId() == null || report.cmdId().isBlank()) {
            return;
        }
        if (!enabled()) {
            return;
        }
        try {
            reportPool().execute(TraceContext.wrap(() -> doSave(report)));
        } catch (RejectedExecutionException ex) {
            droppedCount.incrementAndGet();
            log.warn("【P3-34 CACHE-WARMUP-REPORT】上报队列已满，本次快照丢弃 | cmdId={} | instanceId={}",
                    report.cmdId(), report.instanceId());
        } catch (RuntimeException ex) {
            droppedCount.incrementAndGet();
            log.warn("【P3-34 CACHE-WARMUP-REPORT】上报提交失败，本次快照丢弃 | cmdId={} | 原因={}",
                    report.cmdId(), rootMessage(ex));
        }
    }

    /**
     * 查询一条指令的集群汇总报表。
     *
     * @param cmdId 指令 ID
     * @return 汇总视图；无数据时 {@code status=notfound}
     */
    public Map<String, Object> getClusterReport(String cmdId) {
        long startAt = System.currentTimeMillis();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("cmdId", cmdId);
        if (cmdId == null || cmdId.isBlank()) {
            view.put("status", QUERY_NOTFOUND);
            view.put("reason", "cmdId 为空");
            view.put("securitySummary", SecuritySummaryRecord.empty().view());   // 【P3-37】兜底全零
            return view;
        }
        if (!enabled()) {
            recordQuery(QUERY_NOTFOUND);
            view.put("status", QUERY_NOTFOUND);
            view.put("reason", "报表上报未开启");
            view.put("securitySummary", SecuritySummaryRecord.empty().view());   // 【P3-37】兜底全零
            return view;
        }
        try {
            Map<Object, Object> entries = hashEntries(reportKey(cmdId));
            if (entries == null || entries.isEmpty()) {
                recordQuery(QUERY_NOTFOUND);
                view.put("status", QUERY_NOTFOUND);
                view.put("reason", "报表不存在或已过期");
                view.put("securitySummary", SecuritySummaryRecord.empty().view());   // 【P3-37】兜底全零
                return view;
            }
            List<WarmupInstanceReport> reports = new ArrayList<>(entries.size());
            for (Object value : entries.values()) {
                WarmupInstanceReport report = decode(String.valueOf(value));
                if (report != null) {
                    reports.add(report);
                }
            }
            recordsAggregate(reports, view, startAt);
            recordQuery(QUERY_SUCCESS);
            return view;
        } catch (RuntimeException ex) {
            recordQuery(QUERY_ERROR);
            view.put("status", QUERY_ERROR);
            view.put("reason", rootMessage(ex));
            log.warn("【P3-34 CACHE-WARMUP-REPORT】报表查询失败 | cmdId={} | 原因={}", cmdId, rootMessage(ex));
            return view;
        }
    }

    /**
     * 按知识库列出最近的指令摘要（不展开实例明细）。
     *
     * @param kbId 知识库 ID
     * @param days 回看天数（null 用默认 7 天）
     * @return 列表视图
     */
    public Map<String, Object> listReports(Long kbId, Integer days) {
        // 【P3-39】存量调用方不传过滤参数，等价 securityFailed=null（返回全量）。
        return listReports(kbId, days, null);
    }

    /**
     * 按知识库列出最近的指令摘要（不展开实例明细），支持按安全异常标记过滤。
     *
     * <p>【P3-39】过滤在内存中后置执行：先按原有逻辑聚合出 {@code securityFailed} 标记，
     * 再按参数筛选，最后才做条数截断。该方式适合小体量报表列表（最多 50 条 / 库），
     * 大数据量场景后续再评估预聚合或独立索引方案。</p>
     *
     * @param kbId           知识库 ID
     * @param days           回看天数（null 用默认 7 天）
     * @param securityFailed true=只看安全异常；false=只看安全正常；null=不过滤（与 P3-38 一致）
     * @return 列表视图，count 为过滤后的条数
     */
    public Map<String, Object> listReports(Long kbId, Integer days, Boolean securityFailed) {
        // 【P3-40】存量调用方不传排序参数，等价 securityFirst=false（保持 submitTime 倒序）。
        return listReports(kbId, days, securityFailed, false);
    }

    /**
     * 按知识库列出最近的指令摘要，支持安全异常过滤与"异常优先置顶"排序。
     *
     * <p>【P3-40】执行顺序严格为：聚合出标记 → 内存过滤 → 内存排序 → 条数截断。
     * 排序是查询侧展示优化，仅作用于当前一批候选条目，不改动 Redis 存储、不新增索引，
     * 适合报表列表小流量场景。</p>
     *
     * @param kbId           知识库 ID
     * @param days           回看天数（null 用默认 7 天）
     * @param securityFailed true=只看异常；false=只看正常；null=不过滤
     * @param securityFirst  true=securityFailed=true 的条目置顶，同组内仍按 submitTime 倒序
     * @return 列表视图，count 与 items 长度一致
     */
    public Map<String, Object> listReports(Long kbId, Integer days, Boolean securityFailed,
                                           boolean securityFirst) {
        // 【P3-41】存量调用方不关心被忽略的非法入参，等价 ignoredParams 为空（不输出该键）。
        return listReports(kbId, days, securityFailed, securityFirst, null);
    }

    /**
     * 按知识库列出最近的指令摘要，支持安全异常过滤、异常优先置顶与非法入参回显。
     *
     * <p>【P3-41】只追加一个可选键 {@code ignoredParams}：当调用方传入了非法查询参数时，
     * 把参数名回显给前端，便于排查"为什么过滤/排序没生效"。参数非法时原有静默降级逻辑不变，
     * 不抛 400、不阻断查询；全部参数合法时不输出该键，保持返回体精简。</p>
     *
     * @param kbId           知识库 ID
     * @param days           回看天数（null 用默认 7 天）
     * @param securityFailed true=只看异常；false=只看正常；null=不过滤
     * @param securityFirst  true=securityFailed=true 的条目置顶，同组内仍按 submitTime 倒序
     * @param ignoredParams  被静默忽略的非法查询参数名；null 或空集合时不输出该键
     * @return 列表视图，count 与 items 长度一致
     */
    public Map<String, Object> listReports(Long kbId, Integer days, Boolean securityFailed,
                                           boolean securityFirst, List<String> ignoredParams) {
        // 【P3-42】懒触发自动回收：开关关闭时这里立刻返回，零开销；异常在方法内部被吞掉。
        maybeLazyPurge();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("kbId", kbId);
        if (kbId == null) {
            view.put("status", QUERY_NOTFOUND);
            view.put("reason", "kbId 为空");
            return withIgnoredParams(view, ignoredParams);
        }
        if (!enabled()) {
            recordQuery(QUERY_NOTFOUND);
            view.put("status", QUERY_NOTFOUND);
            view.put("reason", "报表上报未开启");
            return withIgnoredParams(view, ignoredParams);
        }
        int windowDays = days == null ? DEFAULT_LIST_DAYS : Math.min(MAX_LIST_DAYS, Math.max(1, days));
        long now = System.currentTimeMillis();
        long from = now - windowDays * 24L * 3600L * 1000L;
        try {
            Set<ZSetOperations.TypedTuple<String>> members = zsetReverseRange(indexKey(kbId), from, now);
            List<Map<String, Object>> items = new ArrayList<>();
            if (members != null) {
                for (ZSetOperations.TypedTuple<String> member : members) {
                    String cmdId = member.getValue();
                    if (cmdId == null) {
                        continue;
                    }
                    Map<Object, Object> entries = hashEntries(reportKey(cmdId));
                    if (entries == null || entries.isEmpty()) {
                        continue;
                    }
                    items.add(listItem(cmdId, entries, member.getScore()));
                }
            }
            // 【P3-39】过滤在聚合之后、条数截断之前执行；count 与返回的 items 长度保持一致。
            // 注意：Redis 侧此前已按 MAX_LIST_SIZE 取出候选集，过滤后不会再从 Redis 补足条数，
            // 因此 securityFailed 过滤在小体量列表下结果准确，超大列表需后续预聚合方案。
            List<Map<String, Object>> filtered = filterBySecurityFailed(items, securityFailed);
            // 【P3-40】排序在过滤之后、截断之前执行：内存排序，只调整展示顺序，
            // 判定口径复用已算好的 securityFailed 布尔（不重算 hasSecurityFailure）。
            List<Map<String, Object>> ordered = sortBySecurityFirst(filtered, securityFirst);
            if (ordered.size() > MAX_LIST_SIZE) {
                ordered = new ArrayList<>(ordered.subList(0, MAX_LIST_SIZE));
            }
            recordQuery(ordered.isEmpty() ? QUERY_NOTFOUND : QUERY_SUCCESS);
            view.put("status", ordered.isEmpty() ? QUERY_NOTFOUND : QUERY_SUCCESS);
            view.put("days", windowDays);
            view.put("count", ordered.size());
            view.put("items", ordered);
            return withIgnoredParams(view, ignoredParams);
        } catch (RuntimeException ex) {
            recordQuery(QUERY_ERROR);
            view.put("status", QUERY_ERROR);
            view.put("reason", rootMessage(ex));
            log.warn("【P3-34 CACHE-WARMUP-REPORT】报表列表查询失败 | kbId={} | 原因={}", kbId, rootMessage(ex));
            return withIgnoredParams(view, ignoredParams);
        }
    }

    /**
     * 【P3-41】把被忽略的非法参数名追加到列表返回体末尾。
     *
     * <p>只在确实存在非法入参时输出，避免给正常请求塞一个空数组；键位置固定在最后，
     * 原有 {@code kbId/status/days/count/items} 的顺序与语义完全不变。</p>
     *
     * @param view          待返回的列表视图
     * @param ignoredParams 被忽略的参数名，可能为 null 或空
     * @return 同一个 view 实例（便于链式 return）
     */
    private Map<String, Object> withIgnoredParams(Map<String, Object> view, List<String> ignoredParams) {
        if (ignoredParams != null && !ignoredParams.isEmpty()) {
            view.put("ignoredParams", ignoredParams);
        }
        return view;
    }

    /**
     * 【P3-39】按安全异常标记做内存过滤。
     *
     * <p>判定口径完全沿用 P3-38 的 {@link WarmupReportItemSummary#hasSecurityFailure}，
     * 此处只读已聚合出的 {@code securityFailed} 布尔，不再重算，避免口径分叉。</p>
     *
     * @param items          已聚合的列表项
     * @param securityFailed true=只看异常；false=只看正常；null=不过滤
     * @return 过滤后的新列表（不修改入参）
     */
    private List<Map<String, Object>> filterBySecurityFailed(List<Map<String, Object>> items,
                                                             Boolean securityFailed) {
        if (items == null || items.isEmpty()) {
            return new ArrayList<>();
        }
        if (securityFailed == null) {
            return items;
        }
        List<Map<String, Object>> result = new ArrayList<>(items.size());
        for (Map<String, Object> item : items) {
            Object flag = item.get("securityFailed");
            boolean failed = flag instanceof Boolean b && b;
            if (failed == securityFailed) {
                result.add(item);
            }
        }
        return result;
    }

    /**
     * 【P3-40】按安全异常标记做内存排序。
     *
     * <p>规则：{@code securityFailed=true} 的条目排在前面；同一分组内按 {@code submitTime}
     * 降序（新任务在前）。{@code securityFirst=false} 时不排序，保留 Redis 侧原有的时间倒序。</p>
     *
     * @param items         过滤后的列表项
     * @param securityFirst 是否启用"异常优先置顶"
     * @return 排序后的新列表（不修改入参）
     */
    private List<Map<String, Object>> sortBySecurityFirst(List<Map<String, Object>> items,
                                                          boolean securityFirst) {
        if (items == null || items.isEmpty() || !securityFirst) {
            return items;
        }
        List<Map<String, Object>> sorted = new ArrayList<>(items);
        sorted.sort(Comparator
                .comparing((Map<String, Object> item) -> item.get("securityFailed") instanceof Boolean b && b,
                        Comparator.reverseOrder())
                .thenComparing(item -> submitTimeOf(item), Comparator.reverseOrder()));
        return sorted;
    }

    /**
     * 读取列表项里的 {@code submitTime}（供排序使用，缺失按 0 处理）。
     *
     * @param item 列表项
     * @return 提交时间毫秒值
     */
    private long submitTimeOf(Map<String, Object> item) {
        Object value = item.get("submitTime");
        return value instanceof Number number ? number.longValue() : 0L;
    }

    /**
     * 手动清理一条指令的全部报表数据。
     *
     * @param cmdId 指令 ID
     * @return true=确实删掉了数据
     */
    public boolean cleanReport(String cmdId) {        if (cmdId == null || cmdId.isBlank()) {
            return false;
        }
        try {
            Boolean removed = withTimeout("warmup-report-clean", cmdId,
                    () -> (Boolean) redisTemplate.delete(reportKey(cmdId)));
            boolean deleted = removed != null && removed;
            if (deleted) {
                log.info("【P3-34 CACHE-WARMUP-REPORT】报表已手动清理 | cmdId={}", cmdId);
            }
            return deleted;
        } catch (RuntimeException ex) {
            log.warn("【P3-34 CACHE-WARMUP-REPORT】报表清理失败 | cmdId={} | 原因={}", cmdId, rootMessage(ex));
            return false;
        }
    }

    /**
     * 【P3-42】按"提交时间早于 before"回收报表。
     *
     * <p>主路径走 {@code ZRANGEBYSCORE index -inf before}（天然带 kbId 维度、天然有时间条件），
     * 对每条 cmdId 先 {@code DEL hash} 再 {@code ZREM index}；{@code ZREM} 返回 0 说明索引
     * 已经过期但 hash 还在，计 {@code skipped} 而不是 {@code deleted}。**绝不使用 KEYS**。</p>
     *
     * <p>{@code dryRun=true} 时只回显将要删除的 cmdId，一个 key 都不删。</p>
     *
     * @param kbId   知识库 ID（必填，索引按 kbId 分桶）
     * @param before 时间水位（毫秒，严格小于该值的报表才删）
     * @param dryRun true=只演练
     * @param limit  本批最多处理多少条（默认 200，上限 1000）
     * @return 清理结果视图
     */
    public Map<String, Object> purgeReports(Long kbId, Long before, boolean dryRun, Integer limit) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("status", "success");
        view.put("kbId", kbId);
        view.put("before", before);
        view.put("dryRun", dryRun);
        if (kbId == null || before == null || before <= 0L) {
            view.put("status", "fail");
            view.put("reason", "kbId-required");
            view.put("scanned", 0);
            view.put("deleted", 0);
            view.put("skipped", 0);
            view.put("remaining", purgeRemaining.get());
            view.put("cmdIds", List.of());
            return view;
        }
        int effectiveLimit = clampPurgeLimit(limit);
        view.put("limit", effectiveLimit);
        List<String> candidates = new ArrayList<>();
        int deleted = 0;
        int skipped = 0;
        int failed = 0;
        try {
            candidates.addAll(zrangeByScore(indexKey(kbId), before, effectiveLimit));
            view.put("scanned", candidates.size());
            if (dryRun) {
                recordPurgeDryRun();
                view.put("deleted", 0);
                view.put("skipped", 0);
                view.put("remaining", candidates.size());
                view.put("cmdIds", candidates);
                log.info("【P3-42 CACHE-WARMUP-REPORT】报表回收演练 | kbId={} | before={} | 命中={} | 上限={}",
                        kbId, before, candidates.size(), effectiveLimit);
                return view;
            }
            for (String cmdId : candidates) {
                try {
                    withTimeout("warmup-report-purge", cmdId, () -> redisTemplate.delete(reportKey(cmdId)));
                    Long removed = withTimeout("warmup-report-purge-index", cmdId,
                            () -> redisTemplate.opsForZSet().remove(indexKey(kbId), cmdId));
                    if (removed != null && removed > 0L) {
                        deleted++;
                        recordPurge(PURGE_DELETED);
                    } else {
                        skipped++;
                        recordPurge(PURGE_SKIPPED);
                    }
                } catch (RuntimeException ex) {
                    failed++;
                    recordPurge(PURGE_FAILED);
                    log.warn("【P3-42 CACHE-WARMUP-REPORT】单条报表回收失败（继续处理后续） | cmdId={} | 原因={}",
                            cmdId, rootMessage(ex));
                }
            }
            if (candidates.isEmpty()) {
                // 主路径没扫到：索引可能缺失/漂移，用受限 SCAN 兜底找残留（最多 3 轮游标）
                List<String> scanned = scanResidualReportKeys(effectiveLimit);
                view.put("scannedResidual", scanned.size());
                if (!scanned.isEmpty()) {
                    log.info("【P3-42 CACHE-WARMUP-REPORT】索引无命中，SCAN 兜底发现残留 | kbId={} | 条数={}",
                            kbId, scanned.size());
                }
            }
            long remaining = safeZcard(indexKey(kbId));
            purgeRemaining.set(remaining);
            purgeDeletedCount.addAndGet(deleted);
            view.put("deleted", deleted);
            view.put("skipped", skipped);
            view.put("failed", failed);
            view.put("remaining", remaining);
            view.put("cmdIds", candidates);
            log.info("【P3-42 CACHE-WARMUP-REPORT】报表回收完成 | kbId={} | before={} | 扫描={} | 删除={} | 跳过={} | 失败={} | 剩余={}",
                    kbId, before, candidates.size(), deleted, skipped, failed, remaining);
            return view;
        } catch (RuntimeException ex) {
            recordPurge(PURGE_FAILED);
            view.put("status", "fail");
            view.put("reason", rootMessage(ex));
            view.put("scanned", candidates.size());
            view.put("deleted", deleted);
            view.put("skipped", skipped);
            view.put("remaining", purgeRemaining.get());
            view.put("cmdIds", candidates);
            log.warn("【P3-42 CACHE-WARMUP-REPORT】报表回收异常 | kbId={} | 原因={}", kbId, rootMessage(ex));
            return view;
        }
    }

    /**
     * 【P3-43】循环分批回收：在 P3-42 单轮实现外侧套一层循环壳，单轮逻辑一行不改。
     *
     * <p>循环条件：{@code untilEmpty=true} 且上一轮仍有候选且轮次 &lt; {@link #MAX_PURGE_ROUND}。
     * 每一轮都复用 {@link #purgeReports(Long, Long, boolean, Integer)}，因此每轮都会独立
     * 上报 {@code report_purge_total} / {@code report_purge_dryrun_total}（带 {@code purge_loop=true}）。</p>
     *
     * <p>演练模式（{@code dryRun=true}）只探测首批：演练不产生删除，重复扫描同一批数据
     * 既不会减少候选、也不会改变结果，循环没有意义，因此固定 {@code rounds=1}。</p>
     *
     * @param kbId       知识库 ID
     * @param before     时间水位（毫秒）
     * @param dryRun     true=只演练
     * @param limit      单批条数（服务侧钳位 1~1000）
     * @param untilEmpty true=循环分批直到无候选或触达轮次上限
     * @return 汇总视图（保留最后一轮字段 + total* / rounds / hitMaxRound）
     */
    public Map<String, Object> purgeReports(Long kbId, Long before, boolean dryRun, Integer limit,
                                            boolean untilEmpty) {
        if (!untilEmpty) {
            Map<String, Object> single = purgeReports(kbId, before, dryRun, limit);
            return summarizePurge(single, "success".equals(single.get("status")) ? 1 : 0, false, false);
        }
        // 循环模式下**首轮也算 loop**：埋点标签必须从头到尾一致，否则首轮会落进 purge_loop=false
        PURGE_LOOP.set(Boolean.TRUE);
        try {
            Map<String, Object> first = purgeReports(kbId, before, dryRun, limit);
            boolean firstOk = "success".equals(first.get("status"));
            if (!firstOk || dryRun) {
                // 演练不删数据，重复扫描同一批没有意义，只探测首批
                return summarizePurge(first, firstOk ? 1 : 0, false, true);
            }
            int rounds = 1;
            int totalScanned = intOf(first, "scanned");
            int totalDeleted = intOf(first, "deleted");
            int totalSkipped = intOf(first, "skipped");
            int totalFailed = intOf(first, "failed");
            Map<String, Object> current = first;
            // 本批取满才说明后面可能还有；取不满即视为已清空，省掉一次空转往返
            int batchLimit = Math.max(1, intOf(current, "limit"));
            while (intOf(current, "scanned") >= batchLimit && rounds < MAX_PURGE_ROUND) {
                current = purgeReports(kbId, before, false, limit);
                rounds++;
                totalScanned += intOf(current, "scanned");
                totalDeleted += intOf(current, "deleted");
                totalSkipped += intOf(current, "skipped");
                totalFailed += intOf(current, "failed");
                if (!"success".equals(current.get("status"))) {
                    break;
                }
                batchLimit = Math.max(1, intOf(current, "limit"));
            }
            boolean hitMaxRound = rounds >= MAX_PURGE_ROUND && intOf(current, "scanned") >= batchLimit;
            Map<String, Object> view = summarizePurge(current, rounds, hitMaxRound, true);
            view.put("totalScanned", totalScanned);
            view.put("totalDeleted", totalDeleted);
            view.put("totalSkipped", totalSkipped);
            view.put("totalFailed", totalFailed);
            log.info("【P3-43 CACHE-WARMUP-REPORT】循环回收完成 | kbId={} | before={} | 轮次={} | 触达上限={} | 累计扫描={} | 累计删除={} | 累计跳过={}",
                    kbId, before, rounds, hitMaxRound, totalScanned, totalDeleted, totalSkipped);
            return view;
        } finally {
            PURGE_LOOP.remove();
        }
    }

    /** 【P3-43】给单轮结果补上循环汇总字段（单轮/演练/失败三种入口共用）。 */
    private Map<String, Object> summarizePurge(Map<String, Object> single, int rounds,
                                               boolean hitMaxRound, boolean untilEmpty) {
        Map<String, Object> view = new LinkedHashMap<>(single);
        view.put("totalScanned", intOf(single, "scanned"));
        view.put("totalDeleted", intOf(single, "deleted"));
        view.put("totalSkipped", intOf(single, "skipped"));
        view.put("totalFailed", intOf(single, "failed"));
        view.put("rounds", rounds);
        view.put("hitMaxRound", hitMaxRound);
        view.put("untilEmpty", untilEmpty);
        return view;
    }

    /** 【P3-43】从视图里取整数计数（缺失/非数字都按 0，避免拆箱 NPE）。 */
    private static int intOf(Map<String, Object> view, String key) {
        Object value = view == null ? null : view.get(key);
        return value instanceof Number number ? number.intValue() : 0;
    }

    /**
     * 【P3-42】列表查询入口的懒触发回收。
     *
     * <p>不加 {@code @Scheduled}、不新增线程池：靠 {@link AtomicLong} 记上次执行时刻 +
     * {@link AtomicBoolean} CAS 抢占，谁先抢到谁跑一次。整个过程包在 try-catch 里，
     * 任何异常只 WARN，<b>绝不影响列表查询本身</b>。</p>
     */
    void maybeLazyPurge() {
        RagWarmupReportPurgeProperties props = purgeProperties;
        if (props == null || !props.isEnabled()) {
            return;
        }
        long now = System.currentTimeMillis();
        long last = lastPurgeAt.get();
        if (now - last < props.intervalMillis()) {
            return;
        }
        if (!purgeRunning.compareAndSet(false, true)) {
            return;
        }
        try {
            lazyPurgeRunCount.incrementAndGet();
            lastPurgeAt.set(now);
            long before = now - props.retainMillis();
            List<Long> kbIds = listIndexKbIds();
            int total = 0;
            for (Long kbId : kbIds) {
                try {
                    Map<String, Object> result = purgeReports(kbId, before, false, PURGE_DEFAULT_LIMIT);
                    Object deleted = result.get("deleted");
                    total += deleted instanceof Number number ? number.intValue() : 0;
                } catch (RuntimeException ex) {
                    log.warn("【P3-42 CACHE-WARMUP-REPORT】懒触发回收单库失败 | kbId={} | 原因={}",
                            kbId, rootMessage(ex));
                }
            }
            log.info("【P3-42 CACHE-WARMUP-REPORT】懒触发回收完成 | 保留天数={} | 水位={} | 清理库数={} | 删除={}",
                    props.safeRetainDays(), before, kbIds.size(), total);
        } catch (RuntimeException ex) {
            log.warn("【P3-42 CACHE-WARMUP-REPORT】懒触发回收异常（忽略，不影响列表查询） | 原因={}",
                    rootMessage(ex));
        } finally {
            purgeRunning.set(false);
        }
    }

    /**
     * 【P3-42】Gauge 读取值：最近一次回收后索引里剩余的报表条数。
     *
     * @return 剩余条数
     */
    public long purgeRemainingGauge() {
        return purgeRemaining.get();
    }

    /**
     * 【P3-42】自动回收是否开启（端点/测试用）。
     *
     * @return true=开启
     */
    public boolean purgeEnabled() {
        RagWarmupReportPurgeProperties props = purgeProperties;
        return props != null && props.isEnabled();
    }

    /**
     * 【P3-42】懒触发真正执行的次数（测试与运维观测用）。
     *
     * @return 抢到 CAS 并完成一次回收流程的次数
     */
    public long lazyPurgeRunCount() {
        return lazyPurgeRunCount.get();
    }

    /**
     * 【P3-42】已回收条数（测试/运维用）。
     *
     * @return 累计删除条数
     */
    public long purgeDeletedTotal() {
        return purgeDeletedCount.get();
    }

    /** 【P3-42】limit 钳位到 [1, 1000]。 */
    private int clampPurgeLimit(Integer limit) {
        int value = limit == null ? PURGE_DEFAULT_LIMIT : limit;
        return Math.min(PURGE_MAX_LIMIT, Math.max(1, value));
    }

    /** 【P3-42】按 score 升序取过期的 cmdId（正序：最老的先删）。 */
    private List<String> zrangeByScore(String key, long max, int limit) {
        Set<String> members = withTimeout("warmup-report-purge-range", key,
                () -> redisTemplate.opsForZSet().rangeByScore(key, 0D, (double) max, 0L, limit));
        return members == null ? List.of() : new ArrayList<>(members);
    }

    /** 【P3-42】索引基数（剩余条数）。 */
    private long safeZcard(String key) {
        Long size = withTimeout("warmup-report-purge-card", key,
                () -> redisTemplate.opsForZSet().zCard(key));
        return size == null ? 0L : size;
    }

    /**
     * 【P3-42】SCAN 兜底：仅在主路径 0 命中时调用，最多 3 轮游标即退出。
     *
     * <p>只做"清点"不做删除——主路径已经能按时间删，兜底只用来把残留暴露到日志/返回值里，
     * 避免为了兜底引入无界删除。**全程不使用 KEYS**。</p>
     */
    private List<String> scanResidualReportKeys(int limit) {
        String prefix = configService.current().reportHashPrefix() + ":";
        List<String> found = new ArrayList<>();
        try (Cursor<String> cursor = redisTemplate.scan(ScanOptions.scanOptions()
                .match(prefix + "*")
                .count(PURGE_SCAN_COUNT)
                .build())) {
            int rounds = 0;
            while (cursor.hasNext() && found.size() < limit && rounds < PURGE_SCAN_MAX_ROUNDS) {
                found.add(cursor.next());
                if (found.size() % PURGE_SCAN_COUNT == 0) {
                    rounds++;
                }
            }
        } catch (RuntimeException ex) {
            log.warn("【P3-42 CACHE-WARMUP-REPORT】SCAN 兜底失败（忽略） | 原因={}", rootMessage(ex));
        }
        return found;
    }

    /** 【P3-42】从索引 ZSet 的 key 名反推库 ID（懒触发按库回收用）。 */
    private List<Long> listIndexKbIds() {
        String prefix = configService.current().reportHashPrefix() + ":index:";
        List<Long> kbIds = new ArrayList<>();
        try (Cursor<String> cursor = redisTemplate.scan(ScanOptions.scanOptions()
                .match(prefix + "*")
                .count(PURGE_SCAN_COUNT)
                .build())) {
            int rounds = 0;
            while (cursor.hasNext() && rounds < PURGE_SCAN_MAX_ROUNDS) {
                String key = cursor.next();
                rounds++;
                try {
                    kbIds.add(Long.valueOf(key.substring(prefix.length())));
                } catch (NumberFormatException ignore) {
                    // 非索引 key，忽略
                }
            }
        } catch (RuntimeException ex) {
            log.warn("【P3-42 CACHE-WARMUP-REPORT】索引扫描失败（忽略） | 原因={}", rootMessage(ex));
        }
        return kbIds;
    }

    private void recordPurge(String result) {
        try {
            if (metrics != null) {
                metrics.recordCacheWarmupReportPurge(result, Boolean.TRUE.equals(PURGE_LOOP.get()));
            }
        } catch (RuntimeException ex) {
            log.warn("【P3-42 CACHE-WARMUP-REPORT】回收埋点失败（忽略） | 原因={}", rootMessage(ex));
        }
    }

    private void recordPurgeDryRun() {
        try {
            if (metrics != null) {
                metrics.recordCacheWarmupReportPurgeDryRun(Boolean.TRUE.equals(PURGE_LOOP.get()));
            }
        } catch (RuntimeException ex) {
            log.warn("【P3-42 CACHE-WARMUP-REPORT】演练埋点失败（忽略） | 原因={}", rootMessage(ex));
        }
    }

    /**
     * 运行状态快照（端点用）。
     *
     * @return 统计视图
     */
    public Map<String, Object> stats() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("enabled", enabled());
        view.put("instanceId", instance == null ? "-" : instance.instanceId());
        view.put("savedCount", savedCount.get());
        view.put("saveFailCount", saveFailCount.get());
        view.put("droppedCount", droppedCount.get());
        view.put("queryCount", queryCount.get());
        view.put("queryNotFoundCount", queryNotFoundCount.get());
        view.put("queryErrorCount", queryErrorCount.get());
        ThreadPoolExecutor pool = reportPool;
        view.put("poolActive", pool == null ? 0 : pool.getActiveCount());
        view.put("poolQueueSize", pool == null ? 0 : pool.getQueue().size());
        return view;
    }

    /**
     * 重置统计计数（端点用）。
     *
     * @return 重置前的上报计数
     */
    public long resetStatistics() {
        long previous = savedCount.get();
        savedCount.set(0L);
        saveFailCount.set(0L);
        droppedCount.set(0L);
        queryCount.set(0L);
        queryNotFoundCount.set(0L);
        queryErrorCount.set(0L);
        return previous;
    }

    /** 停机：丢弃未上报的快照（报表本来就是尽力而为）。 */
    @PreDestroy
    public void destroy() {
        ThreadPoolExecutor pool = reportPool;
        if (pool == null) {
            return;
        }
        pool.shutdown();
        try {
            if (!pool.awaitTermination(2L, TimeUnit.SECONDS)) {
                pool.shutdownNow();
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            pool.shutdownNow();
        }
    }

    // ------------------------------------------------------------------ 内部实现

    private void doSave(WarmupInstanceReport report) {
        try {
            String json = objectMapper.writeValueAsString(report);
            String key = reportKey(report.cmdId());
            int ttl = configService.current().reportTtlSec();
            withTimeout("warmup-report-save", report.cmdId(), () -> {
                redisTemplate.opsForHash().put(key, report.instanceId(), json);
                redisTemplate.expire(key, ttl, TimeUnit.SECONDS);
                return Boolean.TRUE;
            });
            if (report.kbId() != null) {
                String indexKey = indexKey(report.kbId());
                withTimeout("warmup-report-index", report.cmdId(), () -> {
                    redisTemplate.opsForZSet().add(indexKey, report.cmdId(), report.submitTime());
                    redisTemplate.expire(indexKey, ttl, TimeUnit.SECONDS);
                    return Boolean.TRUE;
                });
            }
            savedCount.incrementAndGet();
            recordSave(RagMetricsConstant.WARMUP_REPORT_STATUS_SUCCESS);
            log.info("【P3-34 CACHE-WARMUP-REPORT】实例快照已上报 | cmdId={} | instanceId={} | 状态={} | 成功={} | 失败={}",
                    report.cmdId(), report.instanceId(), report.state(),
                    report.successCount(), report.failCount());
        } catch (RagRedisTimeoutException ex) {
            saveFailCount.incrementAndGet();
            recordSave(RagMetricsConstant.WARMUP_REPORT_STATUS_FAIL);
            log.warn("【P3-34 CACHE-WARMUP-REPORT】上报超时，本次快照丢弃（不影响预热） | cmdId={} | 原因={}",
                    report.cmdId(), rootMessage(ex));
        } catch (Exception ex) {
            saveFailCount.incrementAndGet();
            recordSave(RagMetricsConstant.WARMUP_REPORT_STATUS_FAIL);
            log.warn("【P3-34 CACHE-WARMUP-REPORT】上报失败，本次快照丢弃（不影响预热） | cmdId={} | 原因={}",
                    report.cmdId(), rootMessage(ex));
        }
    }

    private void recordsAggregate(List<WarmupInstanceReport> reports, Map<String, Object> view, long startAt) {
        int running = 0;
        int success = 0;
        int fail = 0;
        int cancelled = 0;
        int totalSuccess = 0;
        int totalFail = 0;
        int totalTimeout = 0;
        int totalSkipped = 0;
        int totalSamples = 0;
        long maxCost = 0L;
        long earliest = Long.MAX_VALUE;
        long latest = 0L;
        reports.sort(Comparator.comparing(WarmupInstanceReport::submitTime));
        List<Map<String, Object>> items = new ArrayList<>(reports.size());
        for (WarmupInstanceReport report : reports) {
            switch (report.state()) {
                case WarmupInstanceReport.STATE_RUNNING -> running++;
                case WarmupInstanceReport.STATE_FAIL -> fail++;
                case WarmupInstanceReport.STATE_CANCELLED -> cancelled++;
                default -> success++;
            }
            totalSuccess += report.successCount();
            totalFail += report.failCount();
            totalTimeout += report.timeoutCount();
            totalSkipped += report.skippedCount();
            totalSamples = Math.max(totalSamples, report.totalSamples());
            maxCost = Math.max(maxCost, report.costMs());
            earliest = Math.min(earliest, report.submitTime());
            latest = Math.max(latest, report.endTs());
            items.add(report.view());
        }
        int totalInstances = reports.size();
        int finished = totalInstances - running;
        int processed = totalSuccess + totalFail + totalTimeout;
        SecuritySummaryRecord securitySummary = SecuritySummaryRecord.of(reports);   // 【P3-37】实时内存聚合
        view.put("status", QUERY_SUCCESS);
        view.put("totalInstances", totalInstances);
        view.put("finishedInstances", finished);
        view.put("runningInstances", running);
        view.put("successInstances", success);
        view.put("failInstances", fail);
        view.put("cancelledInstances", cancelled);
        view.put("totalSamples", totalSamples);
        view.put("totalSuccess", totalSuccess);
        view.put("totalFail", totalFail);
        view.put("totalTimeout", totalTimeout);
        view.put("totalSkipped", totalSkipped);
        view.put("globalSuccessRatio", processed <= 0 ? 0D : round((double) totalSuccess / processed));
        view.put("maxCostMs", maxCost);
        view.put("submitTime", earliest == Long.MAX_VALUE ? 0L : earliest);
        view.put("lastEndTs", latest);
        view.put("aggregateCostMs", System.currentTimeMillis() - startAt);
        // 【P3-37】仅在单 cmdId 汇总接口的顶层追加安全结果计数，原有字段与顺序不变。
        view.put("securitySummary", securitySummary.view());
        view.put("instances", items);
        recordAggregate(System.currentTimeMillis() - startAt);
        log.debug("【P3-37 CACHE-WARMUP-REPORT】安全结果分布汇总 | total={} | summary={}",
                securitySummary.total(), securitySummary.view());
    }

    private Map<String, Object> listItem(String cmdId, Map<Object, Object> entries, Double score) {
        int total = 0;
        int finished = 0;
        int successCount = 0;
        int failCount = 0;
        int timeoutCount = 0;
        Long kbId = null;
        Long triggerUserId = null;
        long submitTime = score == null ? 0L : score.longValue();
        List<WarmupInstanceReport> reports = new ArrayList<>();
        for (Object value : entries.values()) {
            WarmupInstanceReport report = decode(String.valueOf(value));
            if (report == null) {
                continue;
            }
            total++;
            reports.add(report);
            if (report.finished()) {
                finished++;
            }
            successCount += report.successCount();
            failCount += report.failCount();
            timeoutCount += report.timeoutCount();
            kbId = report.kbId();
            triggerUserId = report.triggerUserId();
            submitTime = report.submitTime();
        }
        // 【P3-38】列表项只带布尔标记，完整安全计数仍只在单 cmdId 详情接口返回。
        boolean securityFailed = WarmupReportItemSummary.hasSecurityFailure(reports);
        WarmupReportItemSummary summary = new WarmupReportItemSummary(
                cmdId, kbId, triggerUserId, submitTime, total, finished,
                successCount, failCount, timeoutCount,
                total <= 0 ? 0D : round((double) finished / total),
                securityFailed);
        return summary.view();
    }

    private WarmupInstanceReport decode(String json) {
        try {
            return objectMapper.readValue(json, WarmupInstanceReport.class);
        } catch (Exception ex) {
            log.warn("【P3-34 CACHE-WARMUP-REPORT】快照反序列化失败，已跳过 | 原因={}", rootMessage(ex));
            return null;
        }
    }

    private Map<Object, Object> hashEntries(String key) {
        return withTimeout("warmup-report-read", key, () -> redisTemplate.opsForHash().entries(key));
    }

    private Set<ZSetOperations.TypedTuple<String>> zsetReverseRange(String key, long from, long to) {
        return withTimeout("warmup-report-list", key,
                () -> redisTemplate.opsForZSet().reverseRangeByScoreWithScores(key, from, to, 0, MAX_LIST_SIZE));
    }

    private <T> T withTimeout(String op, String keyDigest, java.util.function.Supplier<T> supplier) {
        if (timeoutWrapper != null) {
            // 复用 P3-23 统一超时包装：Redis 变慢时最多等一个全局超时窗口，绝不无限阻塞
            return timeoutWrapper.execute("command", op, keyDigest, supplier);
        }
        return supplier.get();
    }

    private String reportKey(String cmdId) {
        return configService.current().reportHashPrefix() + ":" + cmdId;
    }

    private String indexKey(Long kbId) {
        return configService.current().reportHashPrefix() + ":index:" + kbId;
    }

    private ThreadPoolExecutor reportPool() {
        ThreadPoolExecutor pool = reportPool;
        if (pool != null) {
            return pool;
        }
        synchronized (this) {
            if (reportPool == null) {
                reportPool = new ThreadPoolExecutor(1, 1, 60L, TimeUnit.SECONDS,
                        new ArrayBlockingQueue<>(REPORT_QUEUE_CAPACITY),
                        runnable -> {
                            Thread thread = new Thread(runnable,
                                    REPORT_THREAD + REPORT_THREAD_SEQ.incrementAndGet());
                            thread.setDaemon(true);
                            return thread;
                        },
                        new ThreadPoolExecutor.AbortPolicy());
            }
            return reportPool;
        }
    }

    private void recordSave(String status) {
        try {
            if (metrics != null) {
                metrics.recordCacheWarmupReportSave(status);
            }
        } catch (RuntimeException ex) {
            log.warn("【P3-34 CACHE-WARMUP-REPORT】上报埋点失败 | 原因={}", rootMessage(ex));
        }
    }

    private void recordQuery(String status) {
        queryCount.incrementAndGet();
        if (QUERY_NOTFOUND.equals(status)) {
            queryNotFoundCount.incrementAndGet();
        } else if (QUERY_ERROR.equals(status)) {
            queryErrorCount.incrementAndGet();
        }
        try {
            if (metrics != null) {
                metrics.recordCacheWarmupReportQuery(status);
            }
        } catch (RuntimeException ex) {
            log.warn("【P3-34 CACHE-WARMUP-REPORT】查询埋点失败 | 原因={}", rootMessage(ex));
        }
    }

    private void recordAggregate(long costMs) {
        try {
            if (metrics != null) {
                metrics.recordCacheWarmupReportAggregate(costMs);
            }
        } catch (RuntimeException ex) {
            log.warn("【P3-34 CACHE-WARMUP-REPORT】聚合埋点失败 | 原因={}", rootMessage(ex));
        }
    }

    private static double round(double value) {
        return Math.round(value * 1000D) / 1000D;
    }

    private static String rootMessage(Throwable throwable) {
        if (throwable == null) {
            return "-";
        }
        Throwable cursor = throwable;
        while (cursor.getCause() != null && cursor.getCause() != cursor) {
            cursor = cursor.getCause();
        }
        String message = cursor.getMessage();
        return message == null || message.isBlank() ? cursor.getClass().getSimpleName() : message;
    }

    /** 生成一个本地指令 ID（单实例触发时用）。 */
    public static String newCmdId() {
        return UUID.randomUUID().toString();
    }
}
