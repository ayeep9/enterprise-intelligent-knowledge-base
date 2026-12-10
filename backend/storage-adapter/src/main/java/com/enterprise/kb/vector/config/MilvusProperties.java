package com.enterprise.kb.vector.config;

import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.cloud.context.config.annotation.RefreshScope;
import org.springframework.stereotype.Component;

/**
 * Milvus 配置，对应 {@code kb.milvus.*}。
 *
 * <p>索引与度量参数之所以做成配置：HNSW 的 {@code M} 与 {@code efConstruction}
 * 直接决定索引体积与召回率，检索时的 {@code ef} 决定"精度 ↔ 延迟"的权衡点，
 * 这些都需要在不改代码的前提下调优。</p>
 *
 * <p>【P4-02】新增 {@code retry} 组并支持热刷新：{@code host/port} 变更时
 * {@link MilvusClientProvider} 会销毁旧客户端、下次访问重新建连，
 * 因此不需要为了换地址重启应用。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Getter
@Setter
@Component
@RefreshScope
@ConfigurationProperties(prefix = "kb.milvus")
public class MilvusProperties {

    /** Milvus 服务地址 */
    private String host = "127.0.0.1";

    /** Milvus 服务端口 */
    private int port = 19530;

    /** 集合名称 */
    private String collectionName = "kb_chunk";

    /** 索引类型：HNSW 在中小规模数据上召回率与延迟表现最优 */
    private String indexType = "HNSW";

    /** 度量类型：向量已 L2 归一化，COSINE 与内积等价 */
    private String metricType = "COSINE";

    /** HNSW 建索引参数：M 为每层最大出边数，efConstruction 为建索引时的候选队列长度 */
    private String indexExtraParam = "{\"M\":16,\"efConstruction\":200}";

    /** 检索参数：ef 越大越准但越慢 */
    private String searchExtraParam = "{\"ef\":64}";

    /** 连接超时（秒） */
    private int connectTimeoutSeconds = 10;

    /** 是否在首次使用时自动创建集合与索引 */
    private boolean autoCreateCollection = true;

    /** 单次插入的最大切片数，避免单请求过大 */
    private int insertBatchSize = 500;

    /**
     * 写入/删除后是否触发 flush。默认 {@code false}。
     *
     * <p><b>为什么默认关闭</b>：flush 会让 Milvus 把 growing segment 封成 sealed segment，
     * 并触发一次索引重建。实测每次写入后 flush 会让单次 upsert 耗时从毫秒级涨到
     * <b>约 10 秒</b>——日志里能看到每次写入后紧跟着一轮 "finish index task success"。
     * 而检索侧用的是 STRONG 一致性，会等待最新时间戳生效，
     * <b>未 flush 的数据同样可被检索到</b>，因此这个等待在默认路径上纯属浪费。</p>
     *
     * <p>仅当需要"立即让 row_count 统计准确"或运维层面要求数据尽快落盘时才打开。</p>
     */
    private boolean flushAfterWrite = false;

    /**
     * 【P6-02 D5】单次 RPC 超时（毫秒）。默认 {@code 10000}。
     *
     * <p><b>为什么必须显式给</b>：Milvus SDK 默认没有调用级超时，只有建连超时。
     * Milvus 停机但端口仍被内核接受（容器摘除、half-open 连接）时，
     * gRPC 调用会一直挂着等 TCP 重传——T-001 台账实测单次删除阻塞约 10 分钟、
     * 检索约 200 秒。给每次 RPC 一个硬超时，才能把"卡住"变成"可控失败"。</p>
     */
    private int rpcTimeoutMs = 10_000;

    /**
     * 【P6-02 D5】SDK 内部重试次数。默认 {@code 0}（关闭 SDK 自带重试）。
     *
     * <p><b>为什么默认关</b>：SDK 的 {@code retry} 是"每次调用内部再试 N 次"，
     * 而业务侧（{@code VectorDeleteService}）还有一层重试，两层相乘才是 T-001 里
     * "删除≈10 分钟"的真实来源。语义上"重试"只应该由业务层负责（它才有退避、
     * 死信、指标），SDK 层退化为单次调用。</p>
     */
    private int sdkMaxRetryTimes = 0;

    /**
     * 【P6-02 D5】慢调用标记阈值（毫秒）。默认 {@code 3000}。
     *
     * <p>单次 RPC 超过该阈值时打一条带 {@code 【D5-MILVUS-SLOW】} 标记的 WARN
     * 并累加指标，用于在"还没超时但已经明显变慢"的阶段就发现 Milvus 劣化。</p>
     */
    private int slowCallThresholdMs = 3_000;

    /**
     * 【P6-02 D5】Milvus 已知不可用时的快速失败开关。默认 {@code true}。
     *
     * <p>提供者处于失败冷却窗口（{@code kb.milvus.retry.failure-cooldown-ms}）时，
     * 业务重试直接短路并落死信，不再"重试 3 次 × 每次等 RPC 超时"。
     * 设 {@code false} 可退回"始终重试"的存量行为。</p>
     */
    private boolean failFastOnUnavailable = true;

    /**
     * 【P6-03】客户端销毁的并发上限。默认 {@code 2}。
     *
     * <p><b>为什么要限并发</b>：Milvus 故障时可能同时有多个请求触发
     * {@code markFailure} → 销毁客户端。SDK 的 {@code close()} 会走 gRPC 关闭握手，
     * 在异常网络下可能阻塞；无上限地并发销毁会同时占住业务线程，把"向量库慢"
     * 放大成"所有写请求都慢"。这里用一个信号量把销毁动作串行化到有限并发，
     * 抢不到名额的销毁直接跳过（连接最终由 GC / 进程退出回收），并打点观测。</p>
     */
    private int destroyMaxConcurrent = 2;

    /**
     * 【P6-03】持续离线判定阈值（秒）。默认 {@code 60}。
     *
     * <p>冷却窗口内的失败可以分成两类，运维处置完全不同：</p>
     * <ul>
     *   <li><b>短时抖动</b>：连续失败时间小于该阈值，通常是网络瞬断 / 容器重启，
     *       等下一次重连即可，告警应当降噪；</li>
     *   <li><b>持续离线</b>：连续失败时间超过该阈值，需要人介入（Milvus 挂了 / 地址错了），
     *       告警必须升级并带上排障字段。</li>
     * </ul>
     */
    private int offlineThresholdSeconds = 60;

    /**
     * 【P6-03】Milvus 故障告警的 webhook 地址（可空）。
     *
     * <p>为空时只输出结构化 WARN 日志（沿用项目"告警先落日志"的默认做法）；
     * 配置后由 {@code MilvusAlertPublisher} 推送 JSON，payload 字段见该类注释
     * （冷却时长 / 客户端状态 / 失败请求数），供企业微信中转服务消费。</p>
     */
    private String alertWebhookUrl = "";

    /**
     * 【P6-04】故障恢复窗口（毫秒）。默认 {@code 10000}，下限 {@code 1000}。
     *
     * <p><b>要解决什么</b>：P6-03 实机发现 Milvus 容器恢复后的<b>第一次</b>调用仍要烧掉
     * 一整个 RPC 超时（实测 10.18s）才重建连接——因为冷却期结束时旧 gRPC 通道已经半死，
     * SDK 要等 TCP 超时才报错，业务侧才拿到新连接。这 10 秒既压在用户请求上，
     * 又会让"恢复后应该很快"的直觉落空。</p>
     *
     * <p><b>怎么做</b>：从"连续失败过"的状态重新进入正常态时，先开一个恢复窗口，
     * 窗口内请求<b>快速失败</b>（标签 {@code recover_window=true}），连接重建交给
     * 后台预探测线程完成；探测成功立即关窗，业务恢复。窗口下限 1 秒是为了避免
     * "刚开窗就关窗"导致预探测还没来得及跑。</p>
     */
    private int recoverWindowMs = 10_000;

    /**
     * 【P6-04】恢复窗口内预探测的单次超时（毫秒）。默认 {@code 2000}。
     *
     * <p>预探测跑在独立线程上，即使超时也只损失后台时间，不会阻塞业务请求；
     * 给一个比正常 RPC 超时更短的窗口，是为了让"恢复失败"尽快反馈成下一次探测。</p>
     */
    private int recoverProbeTimeoutMs = 2_000;

    /**
     * 【P6-04】冷却队列最大容量。默认 {@code 128}。
     *
     * <p>冷却队列只记录"最近哪些请求触发了失败"，供运维查询与排障；
     * 它是<b>纯内存、有界</b>的：写满之后<b>丢弃新记录</b>（不是丢旧记录），
     * 并累加 {@code app.milvus.cooldown_queue_overflow_total}。
     * 丢弃新记录而不是淘汰旧记录，是为了保留"故障是怎么开始的"这段现场。</p>
     */
    private int cooldownQueueMaxSize = 128;

    /**
     * 【P6-04】告警静默窗口（毫秒）。默认 {@code 60000}，{@code 0} 表示不静默。
     *
     * <p>同一故障维度（实例 + 故障类型）在窗口内只推送一次企微告警，
     * 避免 Milvus 抖动期间每 5 秒一条刷屏；状态恢复时单独发一条恢复通知。
     * 窗口不要设得过大，否则真实故障会被长时间屏蔽（见 P6-04 风险备注）。</p>
     */
    private long alertSilenceWindowMs = 60_000L;

    /**
     * 【P6-05】集合预热保护开关，默认开启。
     *
     * <p>Milvus 刚启动时 {@code loadCollection} 往往要几秒到十几秒，期间的
     * {@code search}/{@code delete} 会"慢但成功"。这类成功调用不是故障证据：
     * 如果按慢调用标记不可用，会把刚恢复的客户端又打回冷却（P6-04 实机已复现）。
     * 打开保护后，预热期内成功调用只记 {@code warmup_slow} 指标与日志，不触发状态流转，
     * 同时把告警静默（{@code reason=collection_warmup}）。失败调用仍照常进冷却。</p>
     */
    /** 【P6-06 D16】后台周期探活间隔（毫秒）：降级态下由守护线程按此周期重建连接。 */
    private int probeIntervalMs = 15_000;

    /** 【P6-06 D16】后台周期探活的初始延迟（毫秒）：错开启动阶段的建连与预检。 */
    private int probeInitialDelayMs = 15_000;

    private boolean warmupProtectionEnabled = true;

    /**
     * 【P6-05】集合预热时长（毫秒），默认 {@code 30000}，区间 1000~600000。
     *
     * <p>从"建连成功"或"异步 reset 探测成功"开始计时；预热保护关闭时该值不生效。</p>
     */
    private int warmupTimeoutMs = 30_000;

    /** 【P4-02】懒初始化重试参数 */
    private Retry retry = new Retry();

    /**
     * 【P4-02】懒初始化重试参数。
     *
     * <p>三个参数解决三个不同的问题，别混为一谈：</p>
     * <ul>
     *   <li>{@code max-attempts}：一次初始化里试几次（应对"Milvus 正在启动、几秒后就绪"）；</li>
     *   <li>{@code backoff-ms}：两次尝试之间的等待，避免把正在恢复的服务打死；</li>
     *   <li>{@code failure-cooldown-ms}：<b>整次失败之后</b>多久不再尝试。
     *       这是保护检索链路的关键——没有它，Milvus 长时间不可用时每个请求都要
     *       重走一遍"3 次尝试 + 退避"，向量路会从"降级"变成"拖慢整条链路"。</li>
     * </ul>
     */
    @Getter
    @Setter
    public static class Retry {

        /** 单次懒初始化的最大尝试次数 */
        private int maxAttempts = 3;

        /** 两次尝试之间的退避（毫秒） */
        private long backoffMs = 500L;

        /** 整次失败后的冷却窗口（毫秒），窗口内直接返回"不可用"不重试 */
        private long failureCooldownMs = 5000L;
    }

    /** 尝试次数上限，防止配置写错把建连拖成几分钟 */
    private static final int MIN_ATTEMPTS = 1;

    private static final int MAX_ATTEMPTS = 5;

    private static final int DEFAULT_ATTEMPTS = 3;

    private static final long MAX_BACKOFF_MS = 5000L;

    private static final long DEFAULT_BACKOFF_MS = 500L;

    private static final long MAX_COOLDOWN_MS = 60_000L;

    private static final long DEFAULT_COOLDOWN_MS = 5000L;

    /** 【P6-02 D5】RPC 超时下限：低于 1 秒会误伤正常写入 */
    private static final int MIN_RPC_TIMEOUT_MS = 1000;

    /** 【P6-02 D5】RPC 超时上限：高于 60 秒就失去"可控"的意义 */
    private static final int MAX_RPC_TIMEOUT_MS = 60_000;

    private static final int DEFAULT_RPC_TIMEOUT_MS = 10_000;

    /** 【P6-02 D5】SDK 重试上限：再多也只是把一次慢调用放大成 N 次 */
    private static final int MAX_SDK_RETRY_TIMES = 5;

    private static final int DEFAULT_SDK_RETRY_TIMES = 0;

    /** 【P6-03】冷却时长下限：小于 1 秒等于没冷却，会让每个请求都重走建连 */
    private static final long MIN_COOLDOWN_MS = 1000L;

    /** 【P6-03】销毁并发上限（1~8）：再多也只会同时压住更多业务线程 */
    private static final int MIN_DESTROY_CONCURRENCY = 1;

    private static final int MAX_DESTROY_CONCURRENCY = 8;

    private static final int DEFAULT_DESTROY_CONCURRENCY = 2;

    /** 【P6-03】持续离线阈值（5s~1h） */
    private static final int MIN_OFFLINE_THRESHOLD_SECONDS = 5;

    private static final int MAX_OFFLINE_THRESHOLD_SECONDS = 3600;

    private static final int DEFAULT_OFFLINE_THRESHOLD_SECONDS = 60;

    private static final int MIN_SLOW_CALL_MS = 100;

    private static final int MAX_SLOW_CALL_MS = 60_000;

    private static final int DEFAULT_SLOW_CALL_MS = 3_000;

    /** 【P6-04】恢复窗口（1s~2min） */
    private static final int MIN_RECOVER_WINDOW_MS = 1000;

    private static final int MAX_RECOVER_WINDOW_MS = 120_000;

    private static final int DEFAULT_RECOVER_WINDOW_MS = 10_000;

    /** 【P6-04】恢复预探测超时（200ms~10s） */
    private static final int MIN_RECOVER_PROBE_TIMEOUT_MS = 200;

    private static final int MAX_RECOVER_PROBE_TIMEOUT_MS = 10_000;

    private static final int DEFAULT_RECOVER_PROBE_TIMEOUT_MS = 2_000;

    /** 【P6-04】冷却队列容量（1~10000） */
    private static final int MIN_COOLDOWN_QUEUE_MAX_SIZE = 1;

    private static final int MAX_COOLDOWN_QUEUE_MAX_SIZE = 10_000;

    private static final int DEFAULT_COOLDOWN_QUEUE_MAX_SIZE = 128;

    /** 【P6-05】集合预热时长（1s~10min） */
    private static final int MIN_WARMUP_MS = 1000;

    private static final int MAX_WARMUP_MS = 600_000;

    private static final int DEFAULT_WARMUP_MS = 30_000;

    /** 【P6-04】告警静默窗口（0~1h，0 = 不静默） */
    private static final long MIN_ALERT_SILENCE_MS = 0L;

    private static final long MAX_ALERT_SILENCE_MS = 3_600_000L;

    private static final long DEFAULT_ALERT_SILENCE_MS = 60_000L;

    /**
     * 重试次数（越界回落默认值，与 P4-01 检索参数的取舍保持一致）。
     *
     * @return 生效值
     */
    public int safeMaxAttempts() {
        int value = retry == null ? DEFAULT_ATTEMPTS : retry.getMaxAttempts();
        return value < MIN_ATTEMPTS || value > MAX_ATTEMPTS ? DEFAULT_ATTEMPTS : value;
    }

    /**
     * 退避毫秒（负值按 0 处理，过大回落默认）。
     *
     * @return 生效值
     */
    public long safeRetryBackoffMs() {
        long value = retry == null ? DEFAULT_BACKOFF_MS : retry.getBackoffMs();
        if (value < 0 || value > MAX_BACKOFF_MS) {
            return DEFAULT_BACKOFF_MS;
        }
        return value;
    }

    /**
     * 失败冷却毫秒。
     *
     * <p>【P6-03】下限收紧到 1 秒：{@code 0} 或负值会退化成"没有冷却"，
     * 每个请求都会重走一遍懒初始化，正是 P6-02 之前的故障放大路径。
     * 越界（含小于 1 秒）统一回落默认 {@code 5000}。</p>
     *
     * @return 生效值
     */
    public long safeFailureCooldownMs() {
        long value = retry == null ? DEFAULT_COOLDOWN_MS : retry.getFailureCooldownMs();
        if (value < MIN_COOLDOWN_MS || value > MAX_COOLDOWN_MS) {
            return DEFAULT_COOLDOWN_MS;
        }
        return value;
    }

    /**
     * 【P6-03】客户端销毁并发上限（越界回落默认）。
     *
     * @return 生效值
     */
    public int safeDestroyMaxConcurrent() {
        int value = destroyMaxConcurrent;
        if (value < MIN_DESTROY_CONCURRENCY || value > MAX_DESTROY_CONCURRENCY) {
            return DEFAULT_DESTROY_CONCURRENCY;
        }
        return value;
    }

    /**
     * 【P6-03】持续离线判定阈值（秒，越界回落默认）。
     *
     * @return 生效值
     */
    public int safeOfflineThresholdSeconds() {
        int value = offlineThresholdSeconds;
        if (value < MIN_OFFLINE_THRESHOLD_SECONDS || value > MAX_OFFLINE_THRESHOLD_SECONDS) {
            return DEFAULT_OFFLINE_THRESHOLD_SECONDS;
        }
        return value;
    }

    /**
     * 【P6-03】告警 webhook 地址（空白视为未配置，返回 null）。
     *
     * @return 地址；未配置返回 null
     */
    public String effectiveAlertWebhookUrl() {
        return alertWebhookUrl == null || alertWebhookUrl.isBlank() ? null : alertWebhookUrl.trim();
    }

    /**
     * 【P6-02 D5】单次 RPC 超时（毫秒，越界回落默认）。
     *
     * @return 生效值
     */
    public int safeRpcTimeoutMs() {
        int value = rpcTimeoutMs;
        return value < MIN_RPC_TIMEOUT_MS || value > MAX_RPC_TIMEOUT_MS ? DEFAULT_RPC_TIMEOUT_MS : value;
    }

    /**
     * 【P6-02 D5】SDK 内部重试次数（越界回落默认，默认 0 = 关闭）。
     *
     * @return 生效值
     */
    public int safeSdkMaxRetryTimes() {
        int value = sdkMaxRetryTimes;
        return value < 0 || value > MAX_SDK_RETRY_TIMES ? DEFAULT_SDK_RETRY_TIMES : value;
    }

    /**
     * 【P6-02 D5】慢调用标记阈值（毫秒，越界回落默认）。
     *
     * @return 生效值
     */
    public int safeSlowCallThresholdMs() {
        int value = slowCallThresholdMs;
        return value < MIN_SLOW_CALL_MS || value > MAX_SLOW_CALL_MS ? DEFAULT_SLOW_CALL_MS : value;
    }

    /**
     * 【P6-04】故障恢复窗口（毫秒，越界回落默认；下限 1 秒）。
     *
     * @return 生效值
     */
    public int safeRecoverWindowMs() {
        int value = recoverWindowMs;
        return value < MIN_RECOVER_WINDOW_MS || value > MAX_RECOVER_WINDOW_MS
                ? DEFAULT_RECOVER_WINDOW_MS : value;
    }

    /**
     * 【P6-04】恢复预探测超时（毫秒，越界回落默认）。
     *
     * @return 生效值
     */
    public int safeRecoverProbeTimeoutMs() {
        int value = recoverProbeTimeoutMs;
        return value < MIN_RECOVER_PROBE_TIMEOUT_MS || value > MAX_RECOVER_PROBE_TIMEOUT_MS
                ? DEFAULT_RECOVER_PROBE_TIMEOUT_MS : value;
    }

    /**
     * 【P6-04】冷却队列容量（越界回落默认）。
     *
     * @return 生效值
     */
    public int safeCooldownQueueMaxSize() {
        int value = cooldownQueueMaxSize;
        return value < MIN_COOLDOWN_QUEUE_MAX_SIZE || value > MAX_COOLDOWN_QUEUE_MAX_SIZE
                ? DEFAULT_COOLDOWN_QUEUE_MAX_SIZE : value;
    }

    /**
     * 【P6-04】告警静默窗口（毫秒，0 = 不静默，越界回落默认）。
     *
     * @return 生效值
     */
    public long safeAlertSilenceWindowMs() {
        long value = alertSilenceWindowMs;
        return value < MIN_ALERT_SILENCE_MS || value > MAX_ALERT_SILENCE_MS
                ? DEFAULT_ALERT_SILENCE_MS : value;
    }

    /**
     * 【P6-05】集合预热时长（毫秒）。保护关闭时返回 0，调用方据此跳过预热分支。
     *
     * @return 生效值；0 表示不启用预热保护
     */
    public long safeWarmupTimeoutMs() {
        if (!warmupProtectionEnabled) {
            return 0L;
        }
        int value = warmupTimeoutMs;
        return value < MIN_WARMUP_MS || value > MAX_WARMUP_MS ? DEFAULT_WARMUP_MS : value;
    }
    // ===== 【P6-06 D16】后台周期探活参数 =====

    /** 探活间隔下限（毫秒）。 */
    private static final int MIN_PROBE_INTERVAL_MS = 5_000;

    /** 探活间隔上限（毫秒）。 */
    private static final int MAX_PROBE_INTERVAL_MS = 600_000;

    /** 探活间隔默认值（毫秒）。 */
    private static final int DEFAULT_PROBE_INTERVAL_MS = 15_000;

    /** 探活初始延迟下限（毫秒）。 */
    private static final int MIN_PROBE_INITIAL_DELAY_MS = 1_000;

    /** 探活初始延迟上限（毫秒）。 */
    private static final int MAX_PROBE_INITIAL_DELAY_MS = 600_000;

    /** 探活初始延迟默认值（毫秒）。 */
    private static final int DEFAULT_PROBE_INITIAL_DELAY_MS = 15_000;

    /**
     * 【P6-06 D16】后台周期探活间隔（越界回落默认，下限 5s 防止把 Milvus 探活打成压力源）。
     *
     * @return 毫秒
     */
    public long safeProbeIntervalMs() {
        if (probeIntervalMs < MIN_PROBE_INTERVAL_MS || probeIntervalMs > MAX_PROBE_INTERVAL_MS) {
            return DEFAULT_PROBE_INTERVAL_MS;
        }
        return probeIntervalMs;
    }

    /**
     * 【P6-06 D16】后台周期探活初始延迟（越界回落默认）。
     *
     * @return 毫秒
     */
    public long safeProbeInitialDelayMs() {
        if (probeInitialDelayMs < MIN_PROBE_INITIAL_DELAY_MS
                || probeInitialDelayMs > MAX_PROBE_INITIAL_DELAY_MS) {
            return DEFAULT_PROBE_INITIAL_DELAY_MS;
        }
        return probeInitialDelayMs;
    }}
