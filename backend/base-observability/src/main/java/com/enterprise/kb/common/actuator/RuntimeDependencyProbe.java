package com.enterprise.kb.common.actuator;

import com.enterprise.kb.common.env.EnvironmentHealthCheckProperties;
import com.enterprise.kb.common.env.HealthChecker;
import com.enterprise.kb.common.env.HealthCheckerFactory;
import com.enterprise.kb.common.env.HealthResult;

import lombok.RequiredArgsConstructor;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 【E-07】运行时依赖探测服务：把"临时探一轮"这件事收敛到一处，
 * 供 {@link EnvPrecheckEndpoint} 的 POST 与 {@link RuntimeDependencyHealthIndicator} 共用。
 *
 * <p>为什么不复用 E-06 的启动预检：E-06 的语义是"失败即终止启动"，会抛
 * {@code BizException}；运维探测必须永不抛，DOWN 只是数据。因此这里只复用检查器与配置，
 * 探测循环独立实现，且不写 {@link com.enterprise.kb.common.env.StartupHealthReport}。</p>
 *
 * <p>探测是<b>同步串行</b>的，单轮耗时上限 ≈ 启用组件数 × 单组件超时 × 重试次数；
 * 调用方（health 指示器）必须自己加缓存，不能每次 {@code /actuator/health} 都真探一轮。</p>
 *
 * @author 企业智能知识库项目组
 */
@Component
@RequiredArgsConstructor
public class RuntimeDependencyProbe {

    private final Environment environment;

    private final EnvironmentHealthCheckProperties precheckProperties;

    /**
     * 立即探测一轮（无缓存，无异常）。
     *
     * @return 各组件结果，顺序与 {@link HealthCheckerFactory#create} 一致（nacos → mysql → redis → milvus → minio）
     */
    public List<HealthResult> probe() {
        List<HealthChecker> checkers = HealthCheckerFactory.create(environment, precheckProperties);
        List<HealthResult> results = new ArrayList<>(checkers.size());
        for (HealthChecker checker : checkers) {
            int timeout = HealthCheckerFactory.resolveTimeout(precheckProperties, checker.component());
            results.add(checker.check(timeout));
        }
        return results;
    }

    /**
     * 探测并封装耗时窗口。
     *
     * @return 带时间戳的探测快照
     */
    public ProbeSnapshot probeSnapshot() {
        long startedAt = System.currentTimeMillis();
        List<HealthResult> results = probe();
        long finishedAt = System.currentTimeMillis();
        return new ProbeSnapshot(results, startedAt, finishedAt);
    }

    /**
     * 一轮探测的结果窗口。
     *
     * @param results    各组件结果（不可变）
     * @param startedAt  开始毫秒
     * @param finishedAt 结束毫秒
     */
    public record ProbeSnapshot(List<HealthResult> results, long startedAt, long finishedAt) {

        /**
         * 紧凑构造：防止调用方传入可变列表后又被外部修改。
         */
        public ProbeSnapshot {
            results = results == null ? List.of() : List.copyOf(results);
        }

        /**
         * 总耗时。
         *
         * @return 毫秒
         */
        public long costMs() {
            return Math.max(0L, finishedAt - startedAt);
        }

        /**
         * 是否全部可用。
         *
         * @return true 表示无 DOWN
         */
        public boolean allUp() {
            return results.stream().allMatch(HealthResult::up);
        }
    }
}
