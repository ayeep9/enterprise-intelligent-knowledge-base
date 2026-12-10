package com.enterprise.kb.common.env;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 【E-06】启动期环境健康预检配置，对应 {@code app.env.health-check.*}。
 *
 * <p><b>为什么放在 {@code app.env} 而不是 {@code kb.*}</b>：这组开关描述的是"进程能不能在这个环境里
 * 站起来"，属于平台底座能力（和 E-05 的迁移开关 {@code app.migration.*} 同一层），不是知识库业务配置；
 * 与业务配置分开放，运维在容器编排里只需要关心 {@code APP_ENV_HEALTH_CHECK_*} 前缀。</p>
 *
 * <p><b>强依赖 / 弱依赖</b>：</p>
 * <ul>
 *     <li>强依赖（默认 nacos、mysql）：不可用时应用<b>没有意义</b>——配置拉不到 / 数据读不到，
 *         按 {@code FAIL_FAST} 直接终止启动，避免"起来了但每个请求都 500"；</li>
 *     <li>弱依赖（默认 redis、milvus、minio）：不可用时应用可以启动并降级（分层缓存退化为直连、
 *         检索报可读错误、上传报存储错误），默认按 {@code SKIP} 继续启动，只告警 + 打点。</li>
 * </ul>
 *
 * <p><b>默认关闭</b>：本地开发（{@code local} / {@code dev}）经常只起 MySQL，
 * 若默认开启预检会导致"本机没开 Redis 就起不来"，因此 {@code enabled} 默认 {@code false}，
 * 由 docker / prod profile 显式打开。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "app.env.health-check")
public class EnvironmentHealthCheckProperties {

    /** 弱依赖失败策略：快速失败 */
    public static final String STRATEGY_FAIL_FAST = "FAIL_FAST";

    /** 弱依赖失败策略：跳过并继续启动（仅告警 + 打点） */
    public static final String STRATEGY_SKIP = "SKIP";

    /** 总开关：false 时完全不做任何探测（不建立任何连接） */
    private boolean enabled = false;

    /** 弱依赖失败时的策略，{@code FAIL_FAST} / {@code SKIP}；强依赖始终 fail-fast */
    private String strategy = STRATEGY_SKIP;

    /** 单个组件探测的连接超时（毫秒） */
    private int connectTimeoutMs = 2000;

    /** 单个组件的重试次数（0 表示只探一次；重试用于"容器刚起来端口还没监听"的抖动） */
    private int retryCount = 1;

    /** 重试间隔（毫秒） */
    private long retryBackoffMs = 200L;

    /** 各组件开关与强弱标记 */
    private final Components components = new Components();

    /** 【E-08】POST 按需探测限流配置 */
    private final RateLimit rateLimit = new RateLimit();

    /**
     * 是否按"弱依赖也快速失败"处理。
     *
     * @return true 表示任何启用的组件失败都终止启动
     */
    public boolean failFast() {
        return STRATEGY_FAIL_FAST.equalsIgnoreCase(strategy == null ? "" : strategy.trim());
    }

    /**
     * 规整后的连接超时，保证落在 [200, 60000] 内，避免非法配置把启动拖成分钟级。
     *
     * @return 生效的超时毫秒数
     */
    public int safeConnectTimeoutMs() {
        if (connectTimeoutMs < 200) {
            return 200;
        }
        return Math.min(connectTimeoutMs, 60_000);
    }

    /**
     * 规整后的重试次数。
     *
     * @return 0~5
     */
    public int safeRetryCount() {
        if (retryCount < 0) {
            return 0;
        }
        return Math.min(retryCount, 5);
    }

    /**
     * 规整后的重试间隔。
     *
     * @return 0~5000 毫秒
     */
    public long safeRetryBackoffMs() {
        if (retryBackoffMs < 0) {
            return 0L;
        }
        return Math.min(retryBackoffMs, 5_000L);
    }

    /**
     * 各组件配置容器。
     */
    @Getter
    @Setter
    public static class Components {

        /** 配置中心（强依赖：配置拉不到就无法正确装配） */
        private Component nacos = Component.of(true, true);

        /** 关系库（强依赖：所有业务数据来源） */
        private Component mysql = Component.of(true, true);

        /** 缓存（弱依赖：分层缓存可退化） */
        private Component redis = Component.of(true, false);

        /** 向量库（弱依赖：检索可降级/报可读错误） */
        private Component milvus = Component.of(true, false);

        /** 对象存储（弱依赖：仅上传/导出受影响） */
        private Component minio = Component.of(true, false);

        /**
         * 以 Map 形式暴露，便于预检器按固定顺序遍历与日志输出。
         *
         * @return 组件名 → 配置（顺序：nacos、mysql、redis、milvus、minio）
         */
        public Map<String, Component> asMap() {
            Map<String, Component> map = new LinkedHashMap<>();
            map.put("nacos", nacos);
            map.put("mysql", mysql);
            map.put("redis", redis);
            map.put("milvus", milvus);
            map.put("minio", minio);
            return map;
        }
    }

    /**
     * 单个组件的开关。
     */
    @Getter
    @Setter
    public static class Component {

        /** 是否探测该组件 */
        private boolean enabled = true;

        /**
         * 强依赖标记的<b>原始配置值</b>（{@code strong}）。
         *
         * <p>刻意声明为 {@code String} 而不是 {@code boolean}：Spring 的宽松绑定在遇到
         * {@code strong: yes!} 这类非法布尔值时会直接抛 {@code ConfigurationPropertiesBindException}，
         * 让整个应用起不来——而强弱规则只是"健康聚合口径"，配错了应该回落到默认矩阵而不是阻塞启动。
         * 因此这里保留原始串，由 {@link DependencyStrengthRules#resolveStrong(String, boolean)} 做宽松解析。</p>
         */
        private String strong;

        /**
         * 代码内默认强弱标记（作为配置缺省或非法时的回落值）。
         *
         * <p>不参与外部绑定：yaml 只写 {@code strong}，缺省时用这里的矩阵。</p>
         */
        private boolean defaultStrong;

        /** 覆盖全局超时（毫秒），为空则用全局值 */
        private Integer timeoutMs;

        /** 覆盖探测地址；为空则由对应组件的配置项推导 */
        private String endpoint;

        /**
         * 构造一个组件配置。
         *
         * @param enabled 是否启用
         * @param strong  是否强依赖
         * @return 组件配置
         */
        public static Component of(boolean enabled, boolean strong) {
            Component component = new Component();
            component.enabled = enabled;
            component.defaultStrong = strong;
            return component;
        }

        /**
         * 生效的强依赖标记。
         *
         * <p>配置未写 → 默认矩阵；写了合法值 → 以配置为准；写了非法值 → 默认矩阵（并由
         * {@link DependencyStrengthConfigValidator} 打 WARN）。</p>
         *
         * @return true 表示强依赖
         */
        public boolean isStrong() {
            return DependencyStrengthRules.resolveStrong(strong, defaultStrong);
        }

        /**
         * 原始配置值（供校验与端点回显，未配置时为 {@code null}）。
         *
         * @return 原始串
         */
        public String rawStrong() {
            return strong;
        }

        /**
         * 代码内默认强弱标记。
         *
         * @return true 表示默认强依赖
         */
        public boolean defaultStrong() {
            return defaultStrong;
        }

        /**
         * 生效超时。
         *
         * @param fallbackMs 全局超时
         * @return 组件级覆盖值或全局值
         */
        public int resolveTimeoutMs(int fallbackMs) {
            if (timeoutMs == null || timeoutMs < 200) {
                return fallbackMs;
            }
            return Math.min(timeoutMs, 60_000);
        }
    }


    /**
     * 【E-08】{@code /actuator/env-precheck} POST 按需探测的单机限流配置。
     *
     * <p><b>为什么只限 POST</b>：GET 读的是内存快照（零成本），启动预检在进程启动时只跑一次，
     * 只有 POST 会真的去打 5 个中间件——限流的目标是"别把运维手抖变成探测风暴"，
     * 因此作用边界刻意收窄到这一个写操作。缓存探测（{@code runtimeDependency}）也不受限流影响。</p>
     *
     * <p><b>单机语义</b>：令牌桶在进程内存里，多副本时每个实例各有一份配额；集群级限流应由
     * 网关/Ingress 承担，这里不做分布式令牌（不引入 Redis 依赖、不增加探活失败面）。</p>
     */
    @Getter
    @Setter
    public static class RateLimit {

        /** 总开关：false 时完全放行（运维排障期可临时关闭） */
        private boolean enabled = true;

        /** 每秒许可数（Guava RateLimiter 的稳定速率） */
        private int permitsPerSecond = 2;

        /** 突发配额：1 秒窗口内最多允许的探测次数（防止"攒够令牌一次性打完"） */
        private int windowBurst = 3;

        /**
         * 规整后的每秒许可数，落在 [1, 100]，避免 0 或负数把接口彻底锁死。
         *
         * @return 生效速率
         */
        public int safePermitsPerSecond() {
            if (permitsPerSecond < 1) {
                return 1;
            }
            return Math.min(permitsPerSecond, 100);
        }

        /**
         * 规整后的突发配额，落在 [1, 1000] 且不小于每秒许可数。
         *
         * @return 生效突发配额
         */
        public int safeWindowBurst() {
            // 突发配额独立判定：允许把突发上限配得比稳态速率更小（更严格的"只准点几下"），
            // 因此这里不能强制 >= permits-per-second，否则配置会被静默放大。
            if (windowBurst < 1) {
                return safePermitsPerSecond();
            }
            return Math.min(windowBurst, 1_000);
        }
    }
}
