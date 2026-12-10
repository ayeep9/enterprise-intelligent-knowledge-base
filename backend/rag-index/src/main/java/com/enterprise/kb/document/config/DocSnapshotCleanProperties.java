package com.enterprise.kb.document.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 【P2-22】文档快照清理配置，对应 {@code kb.doc.snapshot.*}。
 *
 * <p><b>两条清理规则</b>（满足任一即清理，但<b>每个文档最新的一条快照永不删除</b>）：</p>
 * <ol>
 *     <li>创建时间超过 {@code retain-days} 的旧快照；</li>
 *     <li>同一 {@code doc_id} 下快照数量超过 {@code max-count-per-doc} 时，删最早的多余快照。</li>
 * </ol>
 *
 * <p><b>与任务给定配置块的关系</b>：任务给定的 5 个键（{@code max-count-per-doc}、
 * {@code retain-days}、{@code clean-cron}、{@code batch-size}、{@code lock-ttl}）全部保留且语义一致；
 * 另外补两个项目惯用/实现必需的键：{@code enabled}（总开关，与 {@code kb.vector.dl.clean.enabled}
 * 等既有清理任务保持一致的运维习惯）与 {@code batch-sleep-ms}（任务要求"批间 sleep"，需要一个可配值）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.doc.snapshot")
public class DocSnapshotCleanProperties {

    /** 总开关：关闭后定时清理不执行，手动触发也被拒绝 */
    private boolean enabled = true;

    /** 单个文档最多保留的历史快照数量；超出则删除最早的（最新一条始终保留） */
    private int maxCountPerDoc = 10;

    /** 快照保留天数；创建时间早于该天数的快照会被清理（最新一条始终保留） */
    private int retainDays = 90;

    /** 清理定时任务 cron（默认凌晨 2 点低峰期） */
    private String cleanCron = "0 0 2 * * ?";

    /** 每批处理行数（分批删除，避免长事务与锁表） */
    private int batchSize = 200;

    /** 清理锁有效期（毫秒）：多实例只允许一个实例执行，持锁实例崩溃后锁自动过期 */
    private long lockTtl = 300000L;

    /** 批次之间的间隔（毫秒）：给数据库与主库复制留喘息时间 */
    private long batchSleepMs = 50L;

    /**
     * 生效的单文档保留数量。
     *
     * <p>最小值 1：无论配置成多少，"每个文档保留最新一条"这条保护都必须成立；
     * 配置 &lt;= 0 时按 1 处理（等价于"每个文档只留最新一条"）。</p>
     *
     * @return 生效保留数量（&gt;= 1）
     */
    public int effectiveMaxCountPerDoc() {
        return Math.max(1, maxCountPerDoc);
    }

    /**
     * 生效的保留天数。
     *
     * <p>最小值 1：配置 &lt;= 0 时按 1 天处理，避免"retain-days=0"被理解成"删除全部"——
     * 真要清空应该走手动运维，而不是让一个手滑的配置把历史全删了。</p>
     *
     * @return 生效保留天数（&gt;= 1）
     */
    public int effectiveRetainDays() {
        return Math.max(1, retainDays);
    }
}
