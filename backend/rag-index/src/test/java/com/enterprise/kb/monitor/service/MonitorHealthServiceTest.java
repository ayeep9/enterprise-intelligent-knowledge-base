package com.enterprise.kb.monitor.service;

import com.enterprise.kb.storage.ObjectStorageClient;
import com.enterprise.kb.storage.StorageFactory;
import com.enterprise.kb.storage.StorageProperties;
import com.enterprise.kb.monitor.config.MonitorProperties;
import com.enterprise.kb.monitor.dto.HealthCheckResponse;
import com.enterprise.kb.monitor.dto.HealthCheckResponse.ComponentHealth;
import com.enterprise.kb.vector.config.MilvusProperties;
import io.milvus.client.MilvusServiceClient;
import io.milvus.param.R;
import io.milvus.param.collection.HasCollectionParam;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 【P2-18】组件健康探测单元测试。
 *
 * <p>覆盖三类场景：<b>全部连通</b>、<b>单组件异常（不影响其它组件）</b>、
 * <b>单组件假死超时（1s 内给出结论且不阻断整体）</b>。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P2-18：组件健康探测")
@org.junit.jupiter.api.Tag("unit")
class MonitorHealthServiceTest {

    private JdbcTemplate jdbcTemplate;
    private StringRedisTemplate redisTemplate;
    private ObjectStorageClient storageClient;
    private StorageFactory storageFactory;
    private MilvusServiceClient milvusClient;
    private StorageProperties storageProperties;
    private MilvusProperties milvusProperties;
    private MonitorProperties properties;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        jdbcTemplate = mock(JdbcTemplate.class);
        redisTemplate = mock(StringRedisTemplate.class);
        storageClient = mock(ObjectStorageClient.class);
        storageFactory = mock(StorageFactory.class);
        milvusClient = mock(MilvusServiceClient.class);

        storageProperties = new StorageProperties();
        storageProperties.setBucket("kb-documents-test");
        when(storageFactory.describe()).thenReturn("minio(endpoint=test, bucket=kb-documents-test)");
        milvusProperties = new MilvusProperties();

        properties = new MonitorProperties();
        properties.setHealthTimeoutMs(1000L);
        properties.setHealthProbeThreads(4);

        // 默认全部连通
        when(jdbcTemplate.queryForObject(eq("SELECT 1"), eq(Integer.class))).thenReturn(1);
        when(redisTemplate.execute(any(RedisCallback.class))).thenReturn("PONG");
        try {
            when(storageClient.bucketExists()).thenReturn(true);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
        // 先构造好替身再打桩：在 when(...) 未完成时嵌套创建 Mockito 替身会触发 UnfinishedStubbing
        R<Boolean> milvusReady = successR(true);
        when(milvusClient.hasCollection(any(HasCollectionParam.class))).thenReturn(milvusReady);
    }

    // ==================================================================
    // TC-M6：全部连通
    // ==================================================================

    @Test
    @DisplayName("TC-M6：四个组件全部连通时整体状态为 UP，且各自给出探测明细")
    void shouldReportAllComponentsUp() {
        HealthCheckResponse response = service().check();

        assertThat(response.status()).isEqualTo(HealthCheckResponse.STATUS_UP);
        assertThat(response.components()).hasSize(4);
        Map<String, ComponentHealth> byName = index(response);
        assertThat(byName.keySet()).containsExactlyInAnyOrder("MYSQL", "REDIS", "MINIO", "MILVUS");
        assertThat(byName.get("MYSQL").status()).isEqualTo(ComponentHealth.STATUS_UP);
        assertThat(byName.get("MYSQL").detail()).contains("SELECT 1");
        assertThat(byName.get("MINIO").detail()).contains("kb-documents-test");
        assertThat(byName.get("MILVUS").detail()).contains(milvusProperties.getCollectionName());
        assertThat(byName.values()).allSatisfy(item -> assertThat(item.error()).isNull());
    }

    // ==================================================================
    // TC-M7：单组件异常不阻断整体
    // ==================================================================

    @Test
    @DisplayName("TC-M7：对象存储异常时仅该组件 DOWN，其余组件正常，整体 DEGRADED 且接口不抛异常")
    void singleComponentFailureShouldNotBreakOthers() throws Exception {
        // bucketExists() 未声明受检异常（统一抽象层已把 SDK 异常收敛为运行时异常），
        // 因此这里用运行时异常模拟"存储不可达"，语义与历史用例一致：仅该组件 DOWN。
        when(storageClient.bucketExists())
                .thenThrow(new IllegalStateException("Connection refused: storage:9000"));

        HealthCheckResponse response = service().check();

        Map<String, ComponentHealth> byName = index(response);
        assertThat(response.status()).isEqualTo(HealthCheckResponse.STATUS_DEGRADED);
        assertThat(byName.get("MINIO").status()).isEqualTo(ComponentHealth.STATUS_DOWN);
        assertThat(byName.get("MINIO").error()).contains("Connection refused");
        assertThat(byName.get("MYSQL").status()).isEqualTo(ComponentHealth.STATUS_UP);
        assertThat(byName.get("REDIS").status()).isEqualTo(ComponentHealth.STATUS_UP);
        assertThat(byName.get("MILVUS").status()).isEqualTo(ComponentHealth.STATUS_UP);
    }

    // ==================================================================
    // TC-M8：单组件假死超时
    // ==================================================================

    @Test
    @DisplayName("TC-M8：组件假死时在超时阈值内判定为 DOWN，其余组件照常返回，总耗时不叠加")
    void hungComponentShouldTimeoutWithoutBlockingOthers() {
        properties.setHealthTimeoutMs(200L);
        when(jdbcTemplate.queryForObject(eq("SELECT 1"), eq(Integer.class))).thenAnswer(invocation -> {
            Thread.sleep(5_000L);
            return 1;
        });

        long startedAt = System.currentTimeMillis();
        HealthCheckResponse response = service().check();
        long elapsed = System.currentTimeMillis() - startedAt;

        Map<String, ComponentHealth> byName = index(response);
        assertThat(byName.get("MYSQL").status()).isEqualTo(ComponentHealth.STATUS_DOWN);
        assertThat(byName.get("MYSQL").error()).contains("探测超时");
        assertThat(byName.get("REDIS").status()).isEqualTo(ComponentHealth.STATUS_UP);
        assertThat(byName.get("MINIO").status()).isEqualTo(ComponentHealth.STATUS_UP);
        assertThat(byName.get("MILVUS").status()).isEqualTo(ComponentHealth.STATUS_UP);
        assertThat(response.status()).isEqualTo(HealthCheckResponse.STATUS_DEGRADED);
        assertThat(elapsed)
                .as("并行探测下总耗时约等于最慢组件，而不是各组件超时之和")
                .isLessThan(2_000L);
    }

    @Test
    @DisplayName("TC-M8：全部组件不可用时整体状态为 DOWN")
    void allComponentsDownShouldReportDown() throws Exception {
        when(jdbcTemplate.queryForObject(anyString(), eq(Integer.class)))
                .thenThrow(new IllegalStateException("db down"));
        when(redisTemplate.execute(any(RedisCallback.class))).thenThrow(new IllegalStateException("redis down"));
        when(storageClient.bucketExists()).thenThrow(new IllegalStateException("storage down"));
        when(milvusClient.hasCollection(any(HasCollectionParam.class)))
                .thenThrow(new IllegalStateException("milvus down"));

        HealthCheckResponse response = service().check();

        assertThat(response.status()).isEqualTo(HealthCheckResponse.STATUS_DOWN);
        assertThat(response.components()).allSatisfy(item ->
                assertThat(item.status()).isEqualTo(ComponentHealth.STATUS_DOWN));
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    /**
     * 构造被测服务（每个用例独立构造，避免线程池串用）。
     *
     * @return 健康探测服务
     */
    private MonitorHealthService service() {
        return new MonitorHealthService(jdbcTemplate, redisTemplate, storageClient, storageFactory,
                milvusClient, milvusProperties, properties);
    }

    /**
     * 组件结果按名称索引。
     *
     * @param response 健康响应
     * @return 名称 → 组件结果
     */
    private Map<String, ComponentHealth> index(HealthCheckResponse response) {
        return response.components().stream()
                .collect(Collectors.toMap(ComponentHealth::name, Function.identity()));
    }

    /**
     * 构造 Milvus 成功响应替身。
     *
     * @param data 集合是否存在
     * @return 响应替身
     */
    private R<Boolean> successR(boolean data) {
        @SuppressWarnings("unchecked")
        R<Boolean> response = mock(R.class);
        when(response.getStatus()).thenReturn(R.Status.Success.getCode());
        when(response.getData()).thenReturn(data);
        return response;
    }
}
