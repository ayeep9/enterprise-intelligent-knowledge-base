package com.enterprise.kb.monitor.service;

import com.enterprise.kb.storage.ObjectStorageClient;
import com.enterprise.kb.storage.StorageFactory;
import com.enterprise.kb.monitor.config.MonitorProperties;
import com.enterprise.kb.monitor.dto.HealthCheckResponse;
import com.enterprise.kb.monitor.dto.HealthCheckResponse.ComponentHealth;
import com.enterprise.kb.vector.config.MilvusProperties;
import com.enterprise.kb.vector.config.MilvusClientProvider;
import io.milvus.client.MilvusServiceClient;
import io.milvus.param.R;
import io.milvus.param.collection.HasCollectionParam;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import com.enterprise.kb.common.trace.TraceContext;

/**
 * 【P2-18】组件连通性探测（MySQL / Redis / MinIO / Milvus）。
 *
 * <p><b>三条硬约束</b>：</p>
 * <ol>
 *     <li><b>超时保护</b>：每个组件探测最多等 {@code kb.monitor.health-timeout-ms}（默认 1s）。
 *         依赖"假死"（TCP 连得上但不回包）时，没有超时的探测会把请求线程一起拖死——</li>
 *     <li><b>故障隔离</b>：单个组件异常/超时只影响它自己的结果，其余组件照常返回，
 *         接口本身永远 HTTP 200 + code 0（这是"体检报告"，它自己必须可用）；</li>
 *     <li><b>并行探测</b>：4 个组件同时探测，总耗时约等于最慢的那个，
 *         而不是 4 个超时相加（串行最坏情况 4 秒）。</li>
 * </ol>
 *
 * <p><b>为什么探测动作选这些</b>：都要求"真实往返"而不是"对象是否存在"——
 * MySQL 用 {@code SELECT 1}、Redis 用 {@code PING}、MinIO 用 {@code bucketExists}
 * （一次真实的 HTTP 往返）、Milvus 用 {@code hasCollection}（一次真实的 gRPC 往返）。
 * 只判断"Bean 有没有被创建"是测不出依赖故障的（Milvus 客户端的连接本就是惰性的）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class MonitorHealthService {

    private static final String COMPONENT_MYSQL = "MYSQL";

    private static final String COMPONENT_REDIS = "REDIS";

    private static final String COMPONENT_MINIO = "MINIO";

    private static final String COMPONENT_MILVUS = "MILVUS";

    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redisTemplate;
    /** 【P2-30】对象存储统一抽象（不再直接依赖 MinIO SDK） */
    private final ObjectStorageClient storageClient;

    /** 【P2-30】当前存储实现描述（健康检查展示） */
    private final StorageFactory storageFactory;
    /** 【P4-02】懒初始化提供者（正常路径）；为 null 时退化为直接使用下面注入的客户端（存量单测） */
    private final MilvusClientProvider milvusClientProvider;

    /** 直接注入的客户端：仅存量单测使用的兼容通道 */
    private final MilvusServiceClient directMilvusClient;
    private final MilvusProperties milvusProperties;
    private final MonitorProperties properties;
    private final ThreadPoolExecutor probeExecutor;

    /**
     * 【P4-02】正常装配：Milvus 客户端改为懒初始化，健康探测时才触发建连。
     *
     * @param jdbcTemplate        JDBC
     * @param redisTemplate       Redis
     * @param storageClient       对象存储
     * @param storageFactory      存储工厂
     * @param milvusClientProvider Milvus 懒初始化提供者
     * @param milvusProperties    Milvus 配置
     * @param properties          监控配置
     */
    @org.springframework.beans.factory.annotation.Autowired
    public MonitorHealthService(JdbcTemplate jdbcTemplate,
                                StringRedisTemplate redisTemplate,
                                ObjectStorageClient storageClient,
                                StorageFactory storageFactory,
                                MilvusClientProvider milvusClientProvider,
                                MilvusProperties milvusProperties,
                                MonitorProperties properties) {
        this(jdbcTemplate, redisTemplate, storageClient, storageFactory,
                milvusClientProvider, null, milvusProperties, properties);
    }

    /**
     * 存量单测兼容构造器：直接注入客户端（不经懒初始化）。
     *
     * @param jdbcTemplate   JDBC
     * @param redisTemplate  Redis
     * @param storageClient  对象存储
     * @param storageFactory 存储工厂
     * @param milvusClient   Milvus 客户端
     * @param milvusProperties Milvus 配置
     * @param properties     监控配置
     */
    public MonitorHealthService(JdbcTemplate jdbcTemplate,
                                StringRedisTemplate redisTemplate,
                                ObjectStorageClient storageClient,
                                StorageFactory storageFactory,
                                MilvusServiceClient milvusClient,
                                MilvusProperties milvusProperties,
                                MonitorProperties properties) {
        this(jdbcTemplate, redisTemplate, storageClient, storageFactory,
                null, milvusClient, milvusProperties, properties);
    }

    private MonitorHealthService(JdbcTemplate jdbcTemplate,
                                StringRedisTemplate redisTemplate,
                                ObjectStorageClient storageClient,
                                StorageFactory storageFactory,
                                MilvusClientProvider milvusClientProvider,
                                MilvusServiceClient directMilvusClient,
                                MilvusProperties milvusProperties,
                                MonitorProperties properties) {
        this.jdbcTemplate = jdbcTemplate;
        this.redisTemplate = redisTemplate;
        this.storageClient = storageClient;
        this.storageFactory = storageFactory;
        this.milvusClientProvider = milvusClientProvider;
        this.directMilvusClient = directMilvusClient;
        this.milvusProperties = milvusProperties;
        this.properties = properties;
        int threads = Math.max(1, properties.getHealthProbeThreads());
        this.probeExecutor = new ThreadPoolExecutor(threads, threads, 30L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(Math.max(1, properties.getHealthQueueCapacity())),
                runnable -> {
                    Thread thread = new Thread(runnable, "monitor-health-probe");
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    /**
     * 执行一次健康探测。
     *
     * @return 健康响应（整体状态 + 各组件状态）
     */
    public HealthCheckResponse check() {
        long startedAt = System.currentTimeMillis();
        long timeoutMs = Math.max(100L, properties.getHealthTimeoutMs());

        // 先全部提交（并行），再逐个收集：总耗时 ≈ 最慢组件耗时，而不是各组件超时之和
        List<Probe> probes = new ArrayList<>(4);
        probes.add(submit(COMPONENT_MYSQL, this::probeMysql, timeoutMs));
        probes.add(submit(COMPONENT_REDIS, this::probeRedis, timeoutMs));
        probes.add(submit(COMPONENT_MINIO, this::probeMinio, timeoutMs));
        probes.add(submit(COMPONENT_MILVUS, this::probeMilvus, timeoutMs));

        List<ComponentHealth> components = new ArrayList<>(probes.size());
        for (Probe probe : probes) {
            components.add(collect(probe, timeoutMs));
        }

        long up = components.stream().filter(item -> ComponentHealth.STATUS_UP.equals(item.status())).count();
        String status = up == components.size()
                ? HealthCheckResponse.STATUS_UP
                : (up == 0 ? HealthCheckResponse.STATUS_DOWN : HealthCheckResponse.STATUS_DEGRADED);
        HealthCheckResponse response = new HealthCheckResponse(status, LocalDateTime.now(),
                System.currentTimeMillis() - startedAt, components);
        log.info("健康探测完成 | 整体状态={} | 耗时={}ms | 明细={}", status, response.elapsedMs(),
                components.stream().map(item -> item.name() + "=" + item.status()).toList());
        return response;
    }

    /**
     * 停机时关闭探测线程池。
     */
    @PreDestroy
    public void shutdown() {
        probeExecutor.shutdownNow();
    }

    // ==================================================================
    // 各组件探测
    // ==================================================================

    /**
     * MySQL：执行一次最轻量的往返查询。
     *
     * @return 补充信息
     * @throws Exception 查询失败（异常统一由收集端转为该组件 DOWN）
     */
    private String probeMysql() throws Exception {
        Integer one = jdbcTemplate.queryForObject("SELECT 1", Integer.class);
        return "SELECT 1 → " + one;
    }

    /**
     * Redis：PING。
     *
     * @return 补充信息（Redis 返回的 PONG）
     * @throws Exception 连接失败
     */
    private String probeRedis() throws Exception {
        String pong = redisTemplate.execute((RedisCallback<String>) connection -> connection.ping());
        return "PING → " + pong;
    }

    /**
     * 对象存储：bucketExists（一次真实 HTTP 往返；bucket 不存在也算连通）。
     *
     * @return 补充信息
     * @throws Exception 存储异常（各实现的受检异常已由适配层收敛）
     */
    private String probeMinio() throws Exception {
        boolean exists = storageClient.bucketExists();
        return storageFactory.describe() + " | bucketExists=" + (exists ? "存在" : "不存在");
    }

    /**
     * Milvus：hasCollection（一次真实的 gRPC 往返；集合不存在也算连通）。
     *
     * @return 补充信息
     * @throws Exception gRPC 调用失败
     */
    private String probeMilvus() throws Exception {
        MilvusServiceClient milvusClient = milvusClientProvider != null
                ? milvusClientProvider.getIfAvailable() : directMilvusClient;
        if (milvusClient == null) {
            throw new IllegalStateException("Milvus 客户端未就绪（懒初始化失败或尚未触发）");
        }
        R<Boolean> response = milvusClient.hasCollection(HasCollectionParam.newBuilder()
                .withCollectionName(milvusProperties.getCollectionName()).build());
        if (response == null || response.getStatus() != R.Status.Success.getCode()) {
            String message = response == null ? "无响应" : response.getMessage();
            throw new IllegalStateException("Milvus 返回失败：" + message);
        }
        return "collection[" + milvusProperties.getCollectionName() + "]="
                + (Boolean.TRUE.equals(response.getData()) ? "存在" : "不存在");
    }

    // ==================================================================
    // 提交与收集（超时 / 异常隔离）
    // ==================================================================

    /**
     * 提交一个探测任务。
     *
     * @param name      组件名
     * @param task      探测逻辑
     * @param timeoutMs 超时（仅用于拒绝时的时间戳记录）
     * @return 探测句柄
     */
    private Probe submit(String name, Callable<String> task, long timeoutMs) {
        long submittedAt = System.currentTimeMillis();
        try {
            return new Probe(name, submittedAt, probeExecutor.submit(TraceContext.wrap(task)), null);
        } catch (RejectedExecutionException ex) {
            // 并发探测过多：明确报"探测繁忙"，而不是让调用方一直等
            log.warn("健康探测被拒绝（探测线程池已满） | component={}", name);
            return new Probe(name, submittedAt, null, "探测繁忙：探测线程池已满，请稍后重试");
        }
    }

    /**
     * 收集探测结果（超时/异常一律转为该组件的 DOWN，不影响其它组件）。
     *
     * @param probe     探测句柄
     * @param timeoutMs 超时毫秒
     * @return 组件结果
     */
    private ComponentHealth collect(Probe probe, long timeoutMs) {
        if (probe.failure() != null) {
            return ComponentHealth.down(probe.name(), 0L, probe.failure());
        }
        try {
            String detail = probe.future().get(timeoutMs, TimeUnit.MILLISECONDS);
            return ComponentHealth.up(probe.name(), System.currentTimeMillis() - probe.submittedAt(), detail);
        } catch (TimeoutException ex) {
            probe.future().cancel(true);
            log.warn("健康探测超时 | component={} | 超时={}ms", probe.name(), timeoutMs);
            return ComponentHealth.down(probe.name(), System.currentTimeMillis() - probe.submittedAt(),
                    "探测超时（>" + timeoutMs + "ms）");
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() == null ? ex : ex.getCause();
            log.warn("健康探测失败 | component={} | 原因={}", probe.name(), cause.getMessage());
            return ComponentHealth.down(probe.name(), System.currentTimeMillis() - probe.submittedAt(),
                    cause.getClass().getSimpleName() + ": " + cause.getMessage());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return ComponentHealth.down(probe.name(), System.currentTimeMillis() - probe.submittedAt(),
                    "探测被中断");
        }
    }

    /**
     * 探测句柄：组件名 + 提交时间 + Future（或提交阶段的失败原因）。
     *
     * @param name        组件名
     * @param submittedAt 提交时间
     * @param future      探测结果 Future（提交失败时为 null）
     * @param failure     提交阶段的失败原因（成功提交时为 null）
     */
    private record Probe(String name, long submittedAt, Future<String> future, String failure) {
    }
}
