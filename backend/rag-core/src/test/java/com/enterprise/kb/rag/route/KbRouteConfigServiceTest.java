package com.enterprise.kb.rag.route;

import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-19】路由配置快照服务单测。
 *
 * <p>主线：①启动期读 Environment 真实值；②合法推送立即生效；③非法推送<b>保留旧快照</b>
 * （不能悄悄切成并行模式，也不能把上一版丢掉，否则一次误推就把线上路由清空）；
 * ④只推一个字段时其余字段沿用上一版。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-19 路由配置快照服务")
@org.junit.jupiter.api.Tag("unit")
class KbRouteConfigServiceTest {

    private static ValidatorFactory factory;

    private MockEnvironment environment;

    private SimpleMeterRegistry registry;

    private RagRetrievalMetrics metrics;

    @BeforeAll
    static void setUpValidator() {
        factory = Validation.buildDefaultValidatorFactory();
    }

    @AfterAll
    static void tearDownValidator() {
        if (factory != null) {
            factory.close();
        }
    }

    @BeforeEach
    void setUp() {
        environment = new MockEnvironment();
        registry = new SimpleMeterRegistry();
        metrics = new RagRetrievalMetrics(registry);
    }

    /**
     * 计数器当前值。
     *
     * @param status success / fail
     * @return 计数
     */
    private double counter(String status) {
        Counter direct = registry.find("kb_rag_route_config_refresh_total").tag("status", status).counter();
        if (direct != null) {
            return direct.count();
        }
        Counter fallback = registry.find("kb_rag_route_config_refresh").tag("status", status).counter();
        return fallback == null ? 0D : fallback.count();
    }

    private KbRouteConfigService service() {
        return new KbRouteConfigService(environment, new KbRouteConfigValidator(factory.getValidator()), metrics);
    }

    @Test
    @DisplayName("启动期快照直接取 Environment 的值")
    void initialSnapshotReadsEnvironment() {
        environment.setProperty("kb.rag.route.mode", "priority_sequence");
        environment.setProperty("kb.rag.route.priority-kb-order", "1002,1001");
        environment.setProperty("kb.rag.route.min-valid-chunk-count", "2");
        environment.setProperty("kb.rag.route.route-per-kb-timeout-ms", "1200");

        KbRouteConfig snapshot = service().current();
        assertThat(snapshot.effectiveMode()).isEqualTo(KbRouteMode.PRIORITY_SEQUENCE);
        assertThat(snapshot.priorityKbOrder()).containsExactly(1002L, 1001L);
        assertThat(snapshot.safeMinValidChunkCount()).isEqualTo(2);
        assertThat(snapshot.safeRoutePerKbTimeoutMs()).isEqualTo(1200L);
    }

    @Test
    @DisplayName("无任何配置时默认并行模式")
    void defaultSnapshotIsParallel() {
        KbRouteConfig snapshot = service().current();
        assertThat(snapshot.effectiveMode()).isEqualTo(KbRouteMode.PARALLEL);
        assertThat(snapshot.priorityRouting()).isFalse();
        assertThat(snapshot.priorityKbOrder()).isEmpty();
    }

    @Test
    @DisplayName("合法推送：串行模式 + 序列立即生效，成功计数 +1")
    void legalPushTakesEffect() {
        KbRouteConfigService service = service();
        environment.setProperty("kb.rag.route.mode", "priority_sequence");
        environment.setProperty("kb.rag.route.priority-kb-order", "1001,1002");

        assertThat(service.reload("test")).isTrue();
        KbRouteConfig snapshot = service.current();
        assertThat(snapshot.effectiveMode()).isEqualTo(KbRouteMode.PRIORITY_SEQUENCE);
        assertThat(snapshot.priorityKbOrder()).containsExactly(1001L, 1002L);
        assertThat(counter("success")).isEqualTo(1D);
    }

    @Test
    @DisplayName("非法推送（串行模式空列表）：拒绝并保留旧快照")
    void illegalPushKeepsPreviousSnapshot() {
        KbRouteConfigService service = service();
        environment.setProperty("kb.rag.route.mode", "priority_sequence");
        environment.setProperty("kb.rag.route.priority-kb-order", "1001");
        assertThat(service.reload("first")).isTrue();

        // 第二次推送：切成串行但列表被清空 → 必须整体拒绝
        environment.setProperty("kb.rag.route.priority-kb-order", "");
        assertThat(service.reload("second")).isFalse();
        assertThat(service.current().priorityKbOrder()).containsExactly(1001L);
        assertThat(counter("fail")).isEqualTo(1D);
    }

    @Test
    @DisplayName("非法推送（重复 kbId）：拒绝且不改变当前序列")
    void duplicatedKbIdPushIsRejected() {
        KbRouteConfigService service = service();
        environment.setProperty("kb.rag.route.mode", "priority_sequence");
        environment.setProperty("kb.rag.route.priority-kb-order", "1001,1002");
        assertThat(service.reload("first")).isTrue();

        environment.setProperty("kb.rag.route.priority-kb-order", "1001,1001");
        assertThat(service.reload("duplicated")).isFalse();
        assertThat(service.current().priorityKbOrder()).containsExactly(1001L, 1002L);
    }

    @Test
    @DisplayName("只推一个字段：其余字段沿用上一版（不是回出厂默认）")
    void partialPushKeepsOtherFields() {
        KbRouteConfigService service = service();
        environment.setProperty("kb.rag.route.mode", "priority_sequence");
        environment.setProperty("kb.rag.route.priority-kb-order", "1001,1002,1003");
        environment.setProperty("kb.rag.route.max-route-depth", "3");
        assertThat(service.reload("first")).isTrue();

        // 只改最小召回条数
        environment.setProperty("kb.rag.route.min-valid-chunk-count", "2");
        assertThat(service.reload("partial")).isTrue();
        KbRouteConfig snapshot = service.current();
        assertThat(snapshot.safeMinValidChunkCount()).isEqualTo(2);
        assertThat(snapshot.priorityKbOrder()).containsExactly(1001L, 1002L, 1003L);
        assertThat(snapshot.safeMaxRouteDepth()).isEqualTo(3);
    }

    @Test
    @DisplayName("数值越界（超时 = 0）：拒绝并保留旧值")
    void outOfRangePushIsRejected() {
        KbRouteConfigService service = service();
        assertThat(service.current().safeRoutePerKbTimeoutMs()).isEqualTo(800L);

        environment.setProperty("kb.rag.route.route-per-kb-timeout-ms", "0");
        assertThat(service.reload("bad-timeout")).isFalse();
        assertThat(service.current().safeRoutePerKbTimeoutMs()).isEqualTo(800L);
        assertThat(counter("fail")).isEqualTo(1D);
    }

    @Test
    @DisplayName("view() 返回只读视图且不含任何凭据字段")
    void viewContainsNoCredentials() {
        KbRouteConfigService service = service();
        environment.setProperty("kb.rag.route.mode", "priority_sequence");
        environment.setProperty("kb.rag.route.priority-kb-order", "1001");
        service.reload("view");

        Map<String, Object> view = service.view();
        assertThat(view).containsKeys("prefix", "mode", "priorityKbOrder", "minValidChunkCount",
                "routePerKbTimeoutMs", "maxRouteDepth", "allowDegradePenetration",
                "refreshSuccessCount", "refreshFailCount", "lastRefreshResult", "lastRefreshTime");
        assertThat(view.get("mode")).isEqualTo("priority_sequence");
        assertThat(view.get("priorityKbOrder")).isEqualTo(List.of(1001L));
        assertThat(view.get("refreshSuccessCount")).isEqualTo(1L);
        assertThat(view.toString().toLowerCase()).doesNotContain("password", "secret", "token");
    }

    @Test
    @DisplayName("默认 allow-degrade-penetration=true，可推送改为 false")
    void degradePenetrationCanBeToggled() {
        KbRouteConfigService service = service();
        assertThat(service.current().allowDegradePenetration()).isTrue();

        environment.setProperty("kb.rag.route.allow-degrade-penetration", "false");
        assertThat(service.reload("no-penetration")).isTrue();
        assertThat(service.current().allowDegradePenetration()).isFalse();
    }
}
