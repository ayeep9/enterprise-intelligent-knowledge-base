package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.cloud.context.config.annotation.RefreshScope;

/**
 * 【P3-33】集群广播式预热调度配置。
 *
 * <p>与 P3-32 的单实例预热配置（{@code kb.rag.cache-warmup}）完全独立：这里只管"指令怎么在集群内分发"，
 * 不重复定义线程池、样本上限等执行参数——执行侧参数仍然由 P3-32 决定。</p>
 *
 * <p>刻意<b>不加</b> {@code @Component} 与类级 {@code @Validated}：</p>
 * <ul>
 *   <li>不加 {@code @Component}：避免 {@code @RefreshScope} 双重代理导致 Binder 初始化拿到空值；</li>
 *   <li>不加类级 {@code @Validated}：绑定阶段抛异常会直接让刷新失败，走不到"保留上一版快照"的兜底。</li>
 * </ul>
 * <p>校验统一由 {@link RagCacheWarmupClusterValidator} 完成，且必须校验<b>原始</b> properties。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@RefreshScope
@ConfigurationProperties(RagCacheWarmupClusterProperties.PREFIX)
public class RagCacheWarmupClusterProperties {

    /** 配置前缀。 */
    public static final String PREFIX = "kb.rag.cache-warmup-cluster";

    /** 默认总开关：关闭（关闭时等价 P3-32 单实例预热，零额外开销）。 */
    public static final boolean DEFAULT_ENABLE = false;

    /** 默认信道名：与缓存失效广播信道（{@code kb:rag:cache:invalidate:broadcast}）完全隔离。 */
    public static final String DEFAULT_CHANNEL_NAME = "rag:cache:warmup:cluster:cmd";

    /** 默认指令有效期（秒）：过期消息直接丢弃，避免 Redis 堆积后补跑陈旧指令。 */
    public static final int DEFAULT_MSG_EXPIRE_SEC = 60;

    /** 默认本机分发并发上限。 */
    public static final int DEFAULT_MAX_CONCURRENT_DISPATCH = 2;

    /** 默认允许"触发本机也执行"。 */
    public static final boolean DEFAULT_ALLOW_SELF_EXECUTE = true;

    /** 指令有效期下限（秒）。 */
    public static final int MIN_MSG_EXPIRE_SEC = 5;

    /** 指令有效期上限（秒）。 */
    public static final int MAX_MSG_EXPIRE_SEC = 3_600;

    /** 分发并发上限下限。 */
    public static final int MIN_CONCURRENT_DISPATCH = 1;

    /** 分发并发上限上限。 */
    public static final int MAX_CONCURRENT_DISPATCH_LIMIT = 8;

    /** 信道名最大长度。 */
    public static final int MAX_CHANNEL_NAME_LENGTH = 200;

    /** 【P3-34】默认关闭报表上报（关闭时预热链路零额外 Redis 写入）。 */
    public static final boolean DEFAULT_REPORT_ENABLE = false;

    /** 【P3-34】默认报表 TTL（秒）：1 小时，够运维观测又不至于长期堆积。 */
    public static final int DEFAULT_REPORT_TTL_SEC = 3_600;

    /** 【P3-34】报表 TTL 下限（秒）：报表没意义得太短，下限 60 秒。 */
    public static final int MIN_REPORT_TTL_SEC = 60;

    /** 【P3-34】报表 TTL 上限（秒）：一天，再长就该走审计而不是热点缓存。 */
    public static final int MAX_REPORT_TTL_SEC = 86_400;

    /** 【P3-34】默认 Redis Hash 前缀（与缓存、信道等其它 key 空间隔离）。 */
    public static final String DEFAULT_REPORT_HASH_PREFIX = "kb:rag:warmup:report";

    /** 【P3-34】默认每个实例最多保留多少条错误摘要。 */
    public static final int DEFAULT_REPORT_MAX_ERROR_LINES = 5;

    /** 【P3-34】错误摘要条数下限。 */
    public static final int MIN_REPORT_MAX_ERROR_LINES = 1;

    /** 【P3-34】错误摘要条数上限（防止单实例快照膨胀）。 */
    public static final int MAX_REPORT_MAX_ERROR_LINES = 20;

    /** 【P3-34】Hash 前缀最大长度。 */
    public static final int MAX_REPORT_HASH_PREFIX_LENGTH = 200;

    /** 【P3-35】默认开启受限只读安全上下文（不注入上下文时集群预热必然鉴权失败）。 */
    public static final boolean DEFAULT_SECURITY_ENABLE = true;

    /** 【P3-35】默认只读权限码：知识库检索，覆盖预热链路需要的全部只读能力。 */
    public static final String DEFAULT_SECURITY_READ_ONLY_PERMISSION_CODE = "kb:search";

    /** 【P3-35】默认临时上下文存活时长（秒）：一次预热任务的合理上限。 */
    public static final int DEFAULT_SECURITY_CONTEXT_TTL_SEC = 120;

    /** 【P3-35】上下文存活时长下限（秒）。 */
    public static final int MIN_SECURITY_CONTEXT_TTL_SEC = 5;

    /** 【P3-35】上下文存活时长上限（秒）：再长就越过"临时"语义。 */
    public static final int MAX_SECURITY_CONTEXT_TTL_SEC = 3_600;

    /** 【P3-35】只读权限码最大长度（sys_permission.perm_code 为 64，这里留余量）。 */
    public static final int MAX_SECURITY_PERMISSION_CODE_LENGTH = 100;

    /** 总开关。 */
    private boolean enable = DEFAULT_ENABLE;

    /** 独立 Redis Pub/Sub 信道。 */
    private String channelName = DEFAULT_CHANNEL_NAME;

    /** 指令有效期（秒）：超范围直接判非法，避免陈旧指令长期在 Redis 里堆积。 */
    @Min(MIN_MSG_EXPIRE_SEC)
    @Max(MAX_MSG_EXPIRE_SEC)
    private int msgExpireSec = DEFAULT_MSG_EXPIRE_SEC;

    /** 本机分发并发上限（收到指令后同时最多跑几个预热任务）。 */
    @Min(MIN_CONCURRENT_DISPATCH)
    @Max(MAX_CONCURRENT_DISPATCH_LIMIT)
    private int maxConcurrentDispatch = DEFAULT_MAX_CONCURRENT_DISPATCH;

    /** 是否允许触发者本机也执行预热。 */
    private boolean allowSelfExecute = DEFAULT_ALLOW_SELF_EXECUTE;

    /** 【P3-34】是否把每个实例的任务快照上报到 Redis（关闭时不上报、查询返回 notfound）。 */
    private boolean reportEnable = DEFAULT_REPORT_ENABLE;

    /** 【P3-34】报表 Hash 的 TTL（秒），整体过期，不长期堆积。 */
    @Min(MIN_REPORT_TTL_SEC)
    @Max(MAX_REPORT_TTL_SEC)
    private int reportTtlSec = DEFAULT_REPORT_TTL_SEC;

    /** 【P3-34】报表 Hash 前缀：真实 key 为 {@code {prefix}:{cmdId}}。 */
    private String reportHashPrefix = DEFAULT_REPORT_HASH_PREFIX;

    /** 【P3-34】每个实例最多上报多少条错误摘要。 */
    @Min(MIN_REPORT_MAX_ERROR_LINES)
    @Max(MAX_REPORT_MAX_ERROR_LINES)
    private int reportMaxErrorLines = DEFAULT_REPORT_MAX_ERROR_LINES;

    /** 【P3-35】是否在集群消费侧构建受限只读安全上下文（关闭时恢复 P3-33 旧行为）。 */
    private boolean securityEnable = DEFAULT_SECURITY_ENABLE;

    /** 【P3-35】受限上下文强制附加的只读权限码（默认知识库检索）。 */
    private String securityReadOnlyPermissionCode = DEFAULT_SECURITY_READ_ONLY_PERMISSION_CODE;

    /** 【P3-35】临时上下文存活时长（秒），仅用于建context时的时间窗校验与日志。 */
    @Min(MIN_SECURITY_CONTEXT_TTL_SEC)
    @Max(MAX_SECURITY_CONTEXT_TTL_SEC)
    private int securityContextTtlSec = DEFAULT_SECURITY_CONTEXT_TTL_SEC;

    /**
     * 总开关状态。
     *
     * @return true=开启
     */
    public boolean enabled() {
        return enable;
    }

    /**
     * 安全取值：信道名（空则回落默认）。
     *
     * @return 信道名
     */
    public String safeChannelName() {
        String value = channelName == null ? "" : channelName.trim();
        return value.isEmpty() ? DEFAULT_CHANNEL_NAME : value;
    }

    /**
     * 安全取值：指令有效期（秒）。
     *
     * @return 5~3600
     */
    public int safeMsgExpireSec() {
        return Math.min(MAX_MSG_EXPIRE_SEC, Math.max(MIN_MSG_EXPIRE_SEC, msgExpireSec));
    }

    /**
     * 安全取值：分发并发上限。
     *
     * @return 1~8
     */
    public int safeMaxConcurrentDispatch() {
        return Math.min(MAX_CONCURRENT_DISPATCH_LIMIT,
                Math.max(MIN_CONCURRENT_DISPATCH, maxConcurrentDispatch));
    }

    /**
     * 【P3-34】安全取值：报表 TTL（秒）。
     *
     * @return 60~86400
     */
    public int safeReportTtlSec() {
        return Math.min(MAX_REPORT_TTL_SEC, Math.max(MIN_REPORT_TTL_SEC, reportTtlSec));
    }

    /**
     * 【P3-34】安全取值：报表 Hash 前缀（空则回落默认）。
     *
     * @return 前缀
     */
    public String safeReportHashPrefix() {
        String value = reportHashPrefix == null ? "" : reportHashPrefix.trim();
        if (value.isEmpty()) {
            value = DEFAULT_REPORT_HASH_PREFIX;
        }
        return value.length() > MAX_REPORT_HASH_PREFIX_LENGTH
                ? value.substring(0, MAX_REPORT_HASH_PREFIX_LENGTH) : value;
    }

    /**
     * 【P3-34】安全取值：错误摘要条数。
     *
     * @return 1~20
     */
    public int safeReportMaxErrorLines() {
        return Math.min(MAX_REPORT_MAX_ERROR_LINES,
                Math.max(MIN_REPORT_MAX_ERROR_LINES, reportMaxErrorLines));
    }

    /**
     * 【P3-35】安全取值：只读权限码（空则回落默认）。
     *
     * @return 权限码
     */
    public String safeSecurityReadOnlyPermissionCode() {
        String value = securityReadOnlyPermissionCode == null ? "" : securityReadOnlyPermissionCode.trim();
        if (value.isEmpty()) {
            value = DEFAULT_SECURITY_READ_ONLY_PERMISSION_CODE;
        }
        return value.length() > MAX_SECURITY_PERMISSION_CODE_LENGTH
                ? value.substring(0, MAX_SECURITY_PERMISSION_CODE_LENGTH) : value;
    }

    /**
     * 【P3-35】安全取值：临时上下文存活时长。
     *
     * @return 5~3600 秒
     */
    public int safeSecurityContextTtlSec() {
        return Math.min(MAX_SECURITY_CONTEXT_TTL_SEC,
                Math.max(MIN_SECURITY_CONTEXT_TTL_SEC, securityContextTtlSec));
    }
}
