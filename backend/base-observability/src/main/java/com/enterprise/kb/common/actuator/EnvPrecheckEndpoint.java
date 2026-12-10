package com.enterprise.kb.common.actuator;

import com.enterprise.kb.common.env.EnvironmentHealthCheckProperties;
import com.enterprise.kb.common.env.HealthResult;
import com.enterprise.kb.common.env.StartupHealthReport;
import com.enterprise.kb.common.trace.TraceContext;
import com.enterprise.kb.common.baserate.BaseRateLimitGuard;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 【E-07】环境预检运维端点：{@code /actuator/env-precheck}。
 *
 * <ul>
 *     <li>{@code GET}：返回<b>本次启动</b>的预检快照（E-06 {@link StartupHealthReport}），只读、不触发任何探测；</li>
 *     <li>{@code POST}：运维按需触发一轮<b>实时</b>依赖连通探测，复用 E-06 的全部检查器，
 *         结果只在本响应里返回，<b>不覆盖</b>启动快照（启动快照代表"进程启动时的现场"，
 *         被运维探测覆盖后就失真了）。</li>
 * </ul>
 *
 * <p><b>为什么不复用 E-06 的 runPreCheck</b>：那段逻辑的语义是"失败就抛异常终止启动"，
 * 运维探测恰恰不能抛——某个库临时不通应该正常返回 DOWN 明细。因此这里只复用检查器与配置，
 * 探测循环收敛在 {@link RuntimeDependencyProbe}，且不写 {@link StartupHealthReport}。</p>
 *
 * <p><b>访问控制</b>：由 {@link ActuatorAccessFilter} 统一处理（OPEN / TOKEN / TOKEN_AND_IP 三档），
 * 本类不重复做鉴权，避免两处规则不一致。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@Endpoint(id = EnvPrecheckEndpoint.ID)
public class EnvPrecheckEndpoint {

    /** 端点 ID */
    public static final String ID = "env-precheck";

    /** 固定日志前缀，与 E-06 保持一致，便于同一 grep 串起启动预检与运维探测 */
    private static final String LOG_TAG = "【E-06 ENV-PRECHECK】";

    private final EnvironmentHealthCheckProperties precheckProperties;

    private final ActuatorProperties actuatorProperties;

    private final ActuatorHealthMetrics metrics;

    private final RuntimeDependencyProbe probe;

    /** 【E-08】按需探测限流器（只作用于本端点的 POST） */
    private final ProbeRateLimiter probeRateLimiter;

    /**
     * 【E-09】底座限流（OPERATE 分组，第二层）。
     *
     * <p>可能为 {@code null}：E-07/E-08 的存量单测走四参兼容构造器，此时不做第二层判定
     * （底座限流默认关闭，不注入与"关闭"等价）。生产环境由六参构造器注入，永不为 null。</p>
     */
    private final BaseRateLimitGuard baseRateLimitGuard;

    /**
     * 【E-08】容器注入构造器。
     *
     * <p>写成显式构造器而不是 {@code @RequiredArgsConstructor}：本类同时保留了 E-07 的四参
     * 兼容构造器，一旦存在多个构造器，Spring 就不再"自动认唯一构造器"，必须显式标注
     * {@code @Autowired}，否则启动会报 {@code No default constructor found}。</p>
     *
     * @param precheckProperties 预检配置
     * @param actuatorProperties Actuator 访问策略
     * @param metrics            指标
     * @param probe              运行时探测
     * @param probeRateLimiter   按需探测限流器（E-08）
     * @param baseRateLimitGuard 底座限流判定器（E-09，OPERATE 分组第二层）
     */
    @Autowired
    public EnvPrecheckEndpoint(EnvironmentHealthCheckProperties precheckProperties,
                               ActuatorProperties actuatorProperties,
                               ActuatorHealthMetrics metrics,
                               RuntimeDependencyProbe probe,
                               ProbeRateLimiter probeRateLimiter,
                               BaseRateLimitGuard baseRateLimitGuard) {
        this.precheckProperties = precheckProperties;
        this.actuatorProperties = actuatorProperties;
        this.metrics = metrics;
        this.probe = probe;
        this.probeRateLimiter = probeRateLimiter;
        this.baseRateLimitGuard = baseRateLimitGuard;
    }

    /**
     * 【E-08】兼容构造器：E-07 期间的单元测试是手工 {@code new EnvPrecheckEndpoint(...)} 四参构造，
     * 这里给一个"永不拒绝"的限流器，保证存量测试一行不用改（限流行为由本类五参构造覆盖）。
     *
     * @param precheckProperties 预检配置
     * @param actuatorProperties Actuator 访问策略
     * @param metrics            指标
     * @param probe              运行时探测
     */
    EnvPrecheckEndpoint(EnvironmentHealthCheckProperties precheckProperties,
                        ActuatorProperties actuatorProperties,
                        ActuatorHealthMetrics metrics,
                        RuntimeDependencyProbe probe) {
        this(precheckProperties, actuatorProperties, metrics, probe,
                new ProbeRateLimiter(precheckProperties, metrics) {
                    @Override
                    public boolean tryAcquire(String profile, String component) {
                        return true;
                    }
                }, null);
    }

    /**
     * GET：读取启动期预检快照。
     *
     * <p>快照是进程内静态数据，应用重启即清空重置；预检关闭时返回 {@code status=empty} 与友好提示，
     * 而不是报错——运维在 local 环境打开端点时看到"这次没预检"才是正确信息。</p>
     *
     * @return 快照视图
     */
    @ReadOperation
    public Map<String, Object> snapshot() {
        StartupHealthReport.Snapshot snapshot = StartupHealthReport.current();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("triggerType", "startup");
        view.put("profile", snapshot.profile());
        view.put("enabled", precheckProperties.isEnabled());
        view.put("executed", snapshot.enabled());
        view.put("strategy", snapshot.strategy());
        view.put("startedAt", snapshot.startedAt());
        view.put("finishedAt", snapshot.finishedAt());
        view.put("costMs", snapshot.costMs());
        view.put("allUp", snapshot.allUp());
        view.put("failure", snapshot.failure());
        view.put("components", components(snapshot.results()));
        if (snapshot.results().isEmpty()) {
            view.put("status", "empty");
            view.put("message", precheckProperties.isEnabled()
                    ? "启动预检已开启但未记录到任何组件结果（可能正在进行中）"
                    : "本次启动未执行环境预检（app.env.health-check.enabled=false），可用 POST 触发实时探测");
        } else {
            view.put("status", snapshot.failure() == null ? "success" : "failed");
        }
        view.put("actuator", actuatorProperties.view());
        return view;
    }

    /**
     * POST：按需触发一轮实时依赖探测。
     *
     * <p>探测是同步串行的，超时与重试参数完全复用 E-06 配置（{@code app.env.health-check.*}），
     * 不新增一套独立参数；单轮耗时上限 ≈ 组件数 × 超时 × 重试次数。结果不写回启动快照。</p>
     *
     * @return 实时探测视图
     */
    @WriteOperation
    public Map<String, Object> trigger() {
        if (!probeRateLimiter.tryAcquire(profile(), ProbeRateLimiter.COMPONENT_ALL)) {
            EnvironmentHealthCheckProperties.RateLimit rateLimit = precheckProperties.getRateLimit();
            throw new ProbeRateLimitException(profile(), ProbeRateLimiter.COMPONENT_ALL,
                    "运维探测触发过于频繁：单机限流 permitsPerSecond=" + rateLimit.safePermitsPerSecond()
                            + "、windowBurst=" + rateLimit.safeWindowBurst() + "，请稍后重试");
        }
        // 【E-09】第二层：先 E-08（上面已通过）再 E-09 OPERATE 分组，任一层拒绝即 429，但错误码不同
        // （10006 = 探测专属，10008 = 底座分组）。GET 快照不经过这里，只受 E-09 过滤器管控。
        if (baseRateLimitGuard != null) {
            baseRateLimitGuard.checkOperateForCurrentRequest("POST /actuator/env-precheck");
        }
        log.info("{}运维按需预检开始 | profile={} | traceId={}", LOG_TAG, profile(), TraceContext.current());
        RuntimeDependencyProbe.ProbeSnapshot snapshot = probe.probeSnapshot();
        List<HealthResult> results = snapshot.results();
        for (HealthResult result : results) {
            log.info("{}运维按需探测 | component={} | strong={} | cost={}ms | result={} | message={} | traceId={}",
                    LOG_TAG, result.component(), isStrong(result.component()), result.costMs(),
                    result.up() ? "UP" : "DOWN", result.message(), TraceContext.current());
        }
        metrics.recordTrigger(ActuatorHealthMetrics.TRIGGER_ON_DEMAND, profile());
        log.info("{}运维按需预检完成 | profile={} | cost={}ms | allUp={} | results=[{}] | traceId={}",
                LOG_TAG, profile(), snapshot.costMs(), snapshot.allUp(),
                results.stream().map(HealthResult::shortText).reduce((a, b) -> a + ", " + b).orElse("none"),
                TraceContext.current());

        Map<String, Object> view = new LinkedHashMap<>();
        view.put("status", "success");
        view.put("triggerType", "on-demand");
        view.put("profile", profile());
        view.put("enabled", precheckProperties.isEnabled());
        view.put("startedAt", snapshot.startedAt());
        view.put("finishedAt", snapshot.finishedAt());
        view.put("costMs", snapshot.costMs());
        view.put("allUp", snapshot.allUp());
        view.put("failure", null);
        view.put("components", components(results));
        view.put("note", "实时探测结果不覆盖启动快照，GET 仍返回本次启动时的预检现场");
        view.put("rateLimit", probeRateLimiter.view());
        if (results.isEmpty()) {
            view.put("status", "empty");
            view.put("message", "没有启用的检查组件（app.env.health-check.components.* 全部关闭）");
        }
        return view;
    }

    /**
     * 组装组件明细：在 E-06 {@link HealthResult#view()} 基础上补齐 {@code strong} 与 {@code timestamp}
     * （E-06 的结果对象刻意保持"无 Spring 依赖、无时钟依赖"，运维视图在这里补）。
     *
     * @param results 探测结果
     * @return 明细列表
     */
    private List<Map<String, Object>> components(List<HealthResult> results) {
        List<Map<String, Object>> items = new ArrayList<>();
        Map<String, EnvironmentHealthCheckProperties.Component> config = precheckProperties.getComponents().asMap();
        long now = System.currentTimeMillis();
        for (HealthResult result : results) {
            Map<String, Object> item = new LinkedHashMap<>(result.view());
            item.put("strong", isStrong(result.component()));
            item.put("timestamp", now);
            items.add(item);
        }
        return items;
    }

    /**
     * 组件是否被配置为强依赖。
     *
     * @param component 组件名
     * @return true 表示强依赖
     */
    private boolean isStrong(String component) {
        EnvironmentHealthCheckProperties.Component config =
                precheckProperties.getComponents().asMap().get(component);
        return config != null && config.isStrong();
    }

    /**
     * 当前 profile。
     *
     * @return profile 名
     */
    private String profile() {
        return metrics.profile();
    }
}
