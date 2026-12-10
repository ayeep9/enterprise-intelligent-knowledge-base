package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.cloud.context.config.annotation.RefreshScope;

/**
 * 【P3-44】预热报表对账巡检配置。
 *
 * <p>挂在 P3-34 的报表树下面（{@code kb.rag.cache-warmup.report.reconcile}），
 * <b>不新增 Nacos dataId</b>——仍写在 {@code kb-rag-cache.yml} 里，和其它
 * {@code kb.rag.cache-*} 配置一起热刷新。</p>
 *
 * <p>配置约定与 P3-25~P3-43 一致：</p>
 * <ul>
 *   <li>类上<b>不加</b> {@code @Component}、不加类级 {@code @Validated}——
 *       避免 @RefreshScope 双重代理，也避免绑定期抛异常把整个刷新打断；</li>
 *   <li>非法值由 {@link #safeScanBatchSize()} / {@link #safeMaxScanRound()} 收敛，
 *       真正需要"拒绝刷新"的校验放在端点侧做，不动既有快照语义。</li>
 * </ul>
 *
 * @author enterprise-kb
 */
@Getter
@Setter
@ToString
@RefreshScope
@ConfigurationProperties(WarmupReportReconcileProperties.PREFIX)
public class WarmupReportReconcileProperties {

    /** 配置前缀。 */
    public static final String PREFIX = "kb.rag.cache-warmup.report.reconcile";

    /** 默认开启：对账是只读巡检，开着比关着安全。 */
    public static final boolean DEFAULT_ENABLED = true;

    /** 默认每批扫描条数。 */
    public static final int DEFAULT_SCAN_BATCH_SIZE = 200;

    /** 默认最多扫描轮次（两条链路合计）。 */
    public static final int DEFAULT_MAX_SCAN_ROUND = 10;

    /** 每批下限。 */
    public static final int MIN_SCAN_BATCH_SIZE = 1;

    /** 每批上限。 */
    public static final int MAX_SCAN_BATCH_SIZE = 500;

    /** 轮次下限。 */
    public static final int MIN_MAX_SCAN_ROUND = 1;

    /** 轮次上限（配置项）。 */
    public static final int MAX_MAX_SCAN_ROUND = 20;

    /** 请求级覆盖轮次的硬上限（防止一次调用扫全库）。 */
    public static final int MAX_OVERRIDE_SCAN_ROUND = 200;

    /** 对账开关；关闭时接口直接返回禁用提示，Redis 一次都不访问。 */
    private boolean enabled = DEFAULT_ENABLED;

    /** 每批扫描条数（ZRANGE 页大小 / SCAN COUNT）。 */
    @Min(MIN_SCAN_BATCH_SIZE)
    @Max(MAX_SCAN_BATCH_SIZE)
    private int scanBatchSize = DEFAULT_SCAN_BATCH_SIZE;

    /** 最多扫描轮次，触达即截断并在结果里标记 {@code hitMaxScanRound=true}。 */
    @Min(MIN_MAX_SCAN_ROUND)
    @Max(MAX_MAX_SCAN_ROUND)
    private int maxScanRound = DEFAULT_MAX_SCAN_ROUND;

    /** 开关（供调用方读，不再触发一次 getter 的装箱）。 */
    public boolean enabled() {
        return enabled;
    }

    /** 收敛后的每批条数。 */
    public int safeScanBatchSize() {
        if (scanBatchSize < MIN_SCAN_BATCH_SIZE) {
            return DEFAULT_SCAN_BATCH_SIZE;
        }
        return Math.min(scanBatchSize, MAX_SCAN_BATCH_SIZE);
    }

    /** 收敛后的轮次上限。 */
    public int safeMaxScanRound() {
        if (maxScanRound < MIN_MAX_SCAN_ROUND) {
            return DEFAULT_MAX_SCAN_ROUND;
        }
        return Math.min(maxScanRound, MAX_MAX_SCAN_ROUND);
    }

    /**
     * 请求级覆盖的轮次上限。
     *
     * <p>允许比配置更大（运维临时排查），但硬顶 {@link #MAX_OVERRIDE_SCAN_ROUND}；
     * 非法/空值回落到配置值。</p>
     *
     * @param override 请求传入的轮次（可空）
     * @return 实际生效的轮次上限
     */
    public int resolveMaxScanRound(Integer override) {
        if (override == null || override < MIN_MAX_SCAN_ROUND) {
            return safeMaxScanRound();
        }
        return Math.min(override, MAX_OVERRIDE_SCAN_ROUND);
    }
}
