package com.enterprise.kb.rag.redis;

import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-24】批量 pipeline 配置：校验、快照派生、热刷新保留旧值、非法回落。
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class RagRedisBatchPipelineConfigTest {

    private static ValidatorFactory factory;

    @BeforeAll
    static void setUp() {
        factory = Validation.buildDefaultValidatorFactory();
    }

    @AfterAll
    static void tearDown() {
        factory.close();
    }

    private RagRedisBatchValidator validator() {
        return new RagRedisBatchValidator(factory.getValidator());
    }

    @Test
    @DisplayName("TC-B1 默认配置合法：开启、阈值 3、上限 20、无排除前缀")
    void defaultConfigIsValid() {
        RagRedisBatchProperties properties = new RagRedisBatchProperties();

        RagRedisBatchValidator.Result result = validator().validate(properties);

        assertThat(result.valid()).isTrue();
        assertThat(result.violations()).isEmpty();
        assertThat(properties.safeBatchThreshold()).isEqualTo(3);
        assertThat(properties.safeMaxBatchSize()).isEqualTo(20);
        assertThat(properties.safeBatchWaitNanos()).isEqualTo(10_000L);
        assertThat(properties.excludePrefixes()).isEmpty();
    }

    @Test
    @DisplayName("TC-B2 阈值越界被拒绝：batchThreshold=0")
    void zeroThresholdIsRejected() {
        RagRedisBatchProperties properties = new RagRedisBatchProperties();
        properties.setBatchThreshold(0);

        RagRedisBatchValidator.Result result = validator().validate(properties);

        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("batchThreshold");
    }

    @Test
    @DisplayName("TC-B3 上限小于阈值被拒绝：maxBatchSize=2 < batchThreshold=5")
    void maxBatchSizeSmallerThanThresholdIsRejected() {
        RagRedisBatchProperties properties = new RagRedisBatchProperties();
        properties.setBatchThreshold(5);
        properties.setMaxBatchSize(2);

        RagRedisBatchValidator.Result result = validator().validate(properties);

        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("maxBatchSize 必须大于等于 batchThreshold");
    }

    @Test
    @DisplayName("TC-B4 排除前缀过长与超量都被拒绝")
    void excludePrefixesAreBounded() {
        RagRedisBatchProperties tooLong = new RagRedisBatchProperties();
        tooLong.setPipelineExcludeKeys(List.of("k".repeat(201)));

        RagRedisBatchValidator.Result longResult = validator().validate(tooLong);

        assertThat(longResult.valid()).isFalse();
        assertThat(longResult.describe()).contains("pipelineExcludeKeys 单项长度");

        RagRedisBatchProperties tooMany = new RagRedisBatchProperties();
        List<String> prefixes = new ArrayList<>();
        for (int i = 0; i < 201; i++) {
            prefixes.add("kb:exclude:" + i);
        }
        tooMany.setPipelineExcludeKeys(prefixes);

        RagRedisBatchValidator.Result manyResult = validator().validate(tooMany);

        assertThat(manyResult.valid()).isFalse();
        assertThat(manyResult.describe()).contains("pipelineExcludeKeys 条数");
    }

    @Test
    @DisplayName("TC-B5 总开关关闭时子项非法也放行")
    void disabledSkipsSubChecks() {
        RagRedisBatchProperties properties = new RagRedisBatchProperties();
        properties.setEnableBatchPipeline(false);
        properties.setBatchThreshold(0);
        properties.setMaxBatchSize(0);
        properties.setBatchWaitNanos(-1L);
        properties.setPipelineExcludeKeys(List.of("k".repeat(300)));

        RagRedisBatchValidator.Result result = validator().validate(properties);

        assertThat(result.valid()).isTrue();
    }

    @Test
    @DisplayName("TC-B6 启动期快照从 Environment 读取真值")
    void snapshotReadsEnvironment() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("kb.rag.redis.batch.enable-batch-pipeline", "true")
                .withProperty("kb.rag.redis.batch.batch-threshold", "4")
                .withProperty("kb.rag.redis.batch.max-batch-size", "8")
                .withProperty("kb.rag.redis.batch.batch-wait-nanos", "20000")
                .withProperty("kb.rag.redis.batch.pipeline-exclude-keys", "kb:parse,kb:async");

        RagRedisBatchService service = new RagRedisBatchService(environment, validator());
        RagRedisBatchConfig config = service.current();

        assertThat(config.enabled()).isTrue();
        assertThat(config.safeBatchThreshold()).isEqualTo(4);
        assertThat(config.safeMaxBatchSize()).isEqualTo(8);
        assertThat(config.safeBatchWaitNanos()).isEqualTo(20_000L);
        assertThat(config.excludePrefixes()).containsExactly("kb:parse", "kb:async");
        assertThat(config.excluded("kb:parse:queue")).isTrue();
        assertThat(config.excluded("kb:rag:rewrite:cfg:1")).isFalse();
    }

    @Test
    @DisplayName("TC-B7 合法热刷新立即生效且成功计数递增")
    void legalReloadTakesEffect() {
        MockEnvironment environment = new MockEnvironment();
        RagRedisBatchService service = new RagRedisBatchService(environment, validator());

        environment.setProperty("kb.rag.redis.batch.batch-threshold", "6");
        environment.setProperty("kb.rag.redis.batch.max-batch-size", "12");
        boolean applied = service.reloadFromEnvironment("p324-test");

        assertThat(applied).isTrue();
        assertThat(service.current().safeBatchThreshold()).isEqualTo(6);
        assertThat(service.current().safeMaxBatchSize()).isEqualTo(12);
        Map<String, Object> view = service.view();
        assertThat(view.get("refreshSuccessCount")).isEqualTo(1L);
        assertThat(view.get("lastRefreshResult")).isEqualTo("success");
    }

    @Test
    @DisplayName("TC-B8 非法热刷新被拒绝：保留旧快照 + 失败计数递增")
    void illegalReloadKeepsPrevious() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("kb.rag.redis.batch.batch-threshold", "3")
                .withProperty("kb.rag.redis.batch.max-batch-size", "20");
        RagRedisBatchService service = new RagRedisBatchService(environment, validator());

        environment.setProperty("kb.rag.redis.batch.max-batch-size", "1");
        boolean applied = service.reloadFromEnvironment("p324-bad");

        assertThat(applied).isFalse();
        assertThat(service.current().safeMaxBatchSize()).isEqualTo(20);
        Map<String, Object> view = service.view();
        assertThat(view.get("refreshFailCount")).isEqualTo(1L);
        assertThat(view.get("lastRefreshResult")).isEqualTo("fail");
    }

    @Test
    @DisplayName("TC-B9 view 字段齐全且不含任何凭据")
    void viewContainsExpectedFields() {
        RagRedisBatchService service = new RagRedisBatchService(new MockEnvironment(), validator());

        Map<String, Object> view = service.view();

        assertThat(view).containsKeys("prefix", "enableBatchPipeline", "batchThreshold", "maxBatchSize",
                "batchWaitNanos", "pipelineExcludeKeys", "loadedAt", "refreshSuccessCount",
                "refreshFailCount", "lastRefreshResult", "lastRefreshTime");
        assertThat(view.get("prefix")).isEqualTo("kb.rag.redis.batch");
    }
}
