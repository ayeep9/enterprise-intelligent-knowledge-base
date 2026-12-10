package com.enterprise.kb.rag.route;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.cloud.context.config.annotation.RefreshScope;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 【P3-19】知识库优先级路由配置（prefix {@code kb.rag.route}）。
 *
 * <p><b>与 P3-18 的关系</b>：配置热刷新沿用同一套模式——{@code @RefreshScope} 让 Spring Cloud
 * 的标准刷新链路能感知变更，但检索链路只认 {@link KbRouteConfigService} 持有的不可变快照；
 * 本类只作为"配置绑定载体"与 JSR380 校验目标，<b>不被检索代码直接读取</b>。</p>
 *
 * <p><b>默认值即兼容</b>：{@code mode=parallel}、空优先级列表、{@code allow-degrade-penetration=true}，
 * 打开前不改变 P3-07 的任何行为。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@RefreshScope
@Component
@ConfigurationProperties(prefix = "kb.rag.route")
public class KbRouteProperties {

    /** 默认单库超时（毫秒）：串行模式下单个知识库最长等待 */
    public static final long DEFAULT_ROUTE_PER_KB_TIMEOUT_MS = 800L;

    /** 默认最小有效召回条数：累计达到该数量即停止向后遍历 */
    public static final int DEFAULT_MIN_VALID_CHUNK_COUNT = 1;

    /** 默认最大路由层数：一条链路最多依次尝试多少个知识库（防"库多到跑不完"） */
    public static final int DEFAULT_MAX_ROUTE_DEPTH = 3;

    /** 路由模式：parallel（默认，P3-07 并行）/ priority_sequence（优先级串行） */
    private String mode = KbRouteMode.PARALLEL.getCode();

    /** 优先级序列（kbId 从高到低）；为空且串行模式时校验不通过 */
    private List<Long> priorityKbOrder = new ArrayList<>();

    /** 最小有效召回条数：累计达到即截断，不再查询后续低优库 */
    private int minValidChunkCount = DEFAULT_MIN_VALID_CHUNK_COUNT;

    /** 单库独立超时（毫秒），防止单个慢库阻塞整条优先级链路 */
    private long routePerKbTimeoutMs = DEFAULT_ROUTE_PER_KB_TIMEOUT_MS;

    /** 最大路由层数（一次链路最多尝试的库数） */
    private int maxRouteDepth = DEFAULT_MAX_ROUTE_DEPTH;

    /** 是否允许降级穿透：true=当前库异常/超时/无结果时继续尝试下一优先级库 */
    private boolean allowDegradePenetration = true;

    /**
     * 生效路由模式（配置值非法时回落 {@link KbRouteMode#PARALLEL}）。
     *
     * @return 路由模式（永不为 null）
     */
    public KbRouteMode effectiveMode() {
        return KbRouteMode.fromCode(mode);
    }

    /**
     * 是否处于优先级串行路由。
     *
     * @return true=串行路由
     */
    public boolean priorityRouting() {
        return effectiveMode() == KbRouteMode.PRIORITY_SEQUENCE;
    }

    /**
     * 优先级序列的安全副本（去空、保序、去重由校验器负责）。
     *
     * @return 序列（永不为 null）
     */
    public List<Long> priorityOrder() {
        if (priorityKbOrder == null || priorityKbOrder.isEmpty()) {
            return List.of();
        }
        List<Long> ordered = new ArrayList<>(priorityKbOrder.size());
        for (Long kbId : priorityKbOrder) {
            if (kbId != null) {
                ordered.add(kbId);
            }
        }
        return List.copyOf(ordered);
    }

    /**
     * 安全的最小召回条数（负数按 0 处理，0 表示"只要有一层返回就截断"）。
     *
     * @return 条数
     */
    public int safeMinValidChunkCount() {
        return Math.max(0, minValidChunkCount);
    }

    /**
     * 安全的单库超时（非正数按默认值处理）。
     *
     * @return 超时（毫秒）
     */
    public long safeRoutePerKbTimeoutMs() {
        return routePerKbTimeoutMs > 0 ? routePerKbTimeoutMs : DEFAULT_ROUTE_PER_KB_TIMEOUT_MS;
    }

    /**
     * 安全的最大路由层数（非正数按默认值处理）。
     *
     * @return 层数
     */
    public int safeMaxRouteDepth() {
        return maxRouteDepth > 0 ? maxRouteDepth : DEFAULT_MAX_ROUTE_DEPTH;
    }
}
