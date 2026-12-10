package com.enterprise.kb.common.tracing;

import brave.sampler.Sampler;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 【E-13】可热切换的采样器。
 *
 * <p><b>要解决的问题</b>：E-12 的采样器是启动时按 {@code TracingProperties} 建一次
 * （{@code Sampler.create(ratio)}），Nacos 改了 {@code sample-ratio} 只有重启才生效。而生产上真正
 * 需要的恰恰是"出问题时把采样率临时打满、问题过去再调回来"，重启一次就把现场丢了。</p>
 *
 * <p><b>为什么不是重建 {@code Tracing} Bean</b>：重建意味着换掉 {@code CurrentTraceContext} 与
 * {@code SpanHandler}，正在飞的 Span 会挂在旧实例上，可能出现"同一请求两个 traceId"的串线。
 * 采样决策只在 Span <b>创建那一刻</b>发生一次，所以只要换掉"决策函数"，就能平滑生效——
 * 已在飞的 Span 不受影响，新请求立刻用新比率。这也是本类存在的全部理由。</p>
 *
 * <p><b>优先级</b>：{@code app.base.tracing.enabled=false} 永远最高——此时 {@link #isSampled(long)}
 * 直接返回 false，即使有人把 ratio 改成 1.0 也不会开始采样。热刷新只能在"已开启"的前提下调比率，
 * 不能把追踪"打开"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class DynamicSampler extends Sampler {

    /** 统一日志前缀 */
    public static final String LOG_TAG = "【E-13 TRACING-REFRESH】";

    /** 当前采样状态（不可变快照，整体替换） */
    private final AtomicReference<State> state = new AtomicReference<>(State.disabled(0L));

    /** 成功应用到运行时的次数（端点可见，用来判断"配置推上去了但没生效"） */
    private final AtomicLong applyCount = new AtomicLong();

    /**
     * 按最新配置重建采样器。
     *
     * <p>只改"决策函数"，不触碰任何已存在的 Span 或 TraceContext。</p>
     *
     * @param properties 最新配置，可为 null（视为关闭）
     * @param source     触发来源（{@code startup} / {@code environment-change} / {@code manual}）
     * @return 应用后的状态
     */
    public State apply(TracingProperties properties, String source) {
        long now = System.currentTimeMillis();
        State next;
        if (properties == null || !properties.isEnabled()) {
            next = State.disabled(now);
        } else {
            String type = properties.safeSamplerType();
            double ratio = properties.safeSampleRatio();
            Sampler delegate = TracingProperties.SAMPLER_CONSTANT.equals(type)
                    ? (properties.isConstantSample() ? Sampler.ALWAYS_SAMPLE : Sampler.NEVER_SAMPLE)
                    : Sampler.create((float) ratio);
            next = new State(true, type, properties.isConstantSample(), ratio, delegate, now);
        }
        State previous = state.getAndSet(next);
        applyCount.incrementAndGet();
        log.info("{}采样策略已应用 | 来源={} | 变更前=[{}] | 变更后=[{}] | traceId={}",
                LOG_TAG, source, previous.describe(), next.describe(), com.enterprise.kb.common.trace.TraceContext.current());
        return next;
    }

    @Override
    public boolean isSampled(long traceId) {
        State current = state.get();
        if (!current.enabled() || current.delegate() == null) {
            return false;
        }
        try {
            return current.delegate().isSampled(traceId);
        } catch (RuntimeException ex) {
            log.warn("{}采样判定失败，按不采样处理 | 原因={}", LOG_TAG, ex.getMessage());
            return false;
        }
    }

    /**
     * 当前生效状态。
     *
     * @return 状态快照
     */
    public State current() {
        return state.get();
    }

    /**
     * 端点/日志用的视图（不含 Sampler 实例本身）。
     *
     * @return 键值视图
     */
    public Map<String, Object> view() {
        State current = state.get();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("enabled", current.enabled());
        view.put("samplerType", current.samplerType());
        view.put("constantSample", current.constantSample());
        view.put("sampleRatio", current.sampleRatio());
        view.put("updatedAt", current.updatedAt());
        view.put("applyCount", applyCount.get());
        return view;
    }

    /**
     * 采样状态快照。
     *
     * @param enabled        是否开启（受总开关约束）
     * @param samplerType    CONSTANT / RATIO
     * @param constantSample CONSTANT 模式下的取值
     * @param sampleRatio    RATIO 模式下的比率
     * @param delegate       底层 Brave 采样器
     * @param updatedAt      生效时间
     */
    public record State(boolean enabled, String samplerType, boolean constantSample,
                        double sampleRatio, Sampler delegate, long updatedAt) {

        /**
         * 关闭态（采样恒 false）。
         *
         * @param updatedAt 生效时间
         * @return 关闭态
         */
        public static State disabled(long updatedAt) {
            return new State(false, TracingProperties.SAMPLER_CONSTANT, false, 0.0D,
                    Sampler.NEVER_SAMPLE, updatedAt);
        }

        /**
         * 日志用的简短描述。
         *
         * @return 例如 {@code ENABLED/RATIO/0.05} 或 {@code DISABLED}
         */
        public String describe() {
            if (!enabled) {
                return "DISABLED";
            }
            return TracingProperties.SAMPLER_CONSTANT.equals(samplerType)
                    ? "ENABLED/CONSTANT/" + constantSample
                    : "ENABLED/RATIO/" + sampleRatio;
        }
    }
}
