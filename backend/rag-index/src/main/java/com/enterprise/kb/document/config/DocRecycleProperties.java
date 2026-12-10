package com.enterprise.kb.document.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 【P6-02/D7】文档回收站保留策略，对应 {@code kb.doc.recycle.*}。
 *
 * <p><b>为什么需要保留期</b>：文档删除改成"软删除 + 保留文件与切片"后，
 * 回收站里被永久删除的文档不再只是丢一行元数据，而是真的会释放 MinIO 对象、
 * Milvus 向量与 {@code kb_chunk} 切片。这类物理清理必须有时限兜底，
 * 否则回收站会无限膨胀（磁盘与向量库都被已删文档长期占用）。</p>
 *
 * <p><b>默认值的选择</b>：保留 30 天、每天 04:30 清理一次、每批 200 条。
 * 30 天贴近常见"误删找回"窗口，同时避免用户对"删了还占空间"产生疑问；
 * 凌晨低峰执行，批量删除避免长事务锁表。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.doc.recycle")
public class DocRecycleProperties {

    /** 总开关：关闭后定时物理清理不执行（回收站查看/恢复不受影响） */
    private boolean enabled = true;

    /** 回收站保留天数：软删除超过该天数的文档会被物理清理（含文件/向量/切片） */
    private int retentionDays = 30;

    /** 物理清理定时任务 cron（默认每天 04:30 低峰期） */
    private String purgeCron = "0 30 4 * * ?";

    /** 每批清理条数（分批删除，避免长事务与锁表） */
    private int purgeBatchSize = 200;

    /** 批次之间的间隔（毫秒）：给数据库与对象存储留喘息时间 */
    private long purgeBatchSleepMs = 50L;

    /**
     * 生效的保留天数。
     *
     * <p>最小值 1：配置 &lt;= 0 时按 1 天处理。绝不允许 {@code retention-days=0}
     * 被理解成"立即清理全部回收站"——手滑配置不应该造成不可恢复的数据清除。</p>
     *
     * @return 生效保留天数（&gt;= 1）
     */
    public int effectiveRetentionDays() {
        return Math.max(1, retentionDays);
    }

    /**
     * 生效的批次大小。
     *
     * @return 生效批次大小（1 ~ 1000）
     */
    public int effectivePurgeBatchSize() {
        return Math.min(1000, Math.max(1, purgeBatchSize));
    }

    /**
     * 生效的批间间隔（毫秒）。
     *
     * @return 生效间隔（0 ~ 5000）
     */
    public long effectivePurgeBatchSleepMs() {
        return Math.min(5000L, Math.max(0L, purgeBatchSleepMs));
    }
}
