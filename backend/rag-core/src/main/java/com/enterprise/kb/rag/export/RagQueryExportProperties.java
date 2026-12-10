package com.enterprise.kb.rag.export;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 【P3-15】检索历史导出配置（{@code kb.rag.export.*}）。
 *
 * <p>全部键在 {@code application-dev.yml} 与 {@code application-isolated.yml} 中各写一份
 * （存量 {@code application.yml} 不动），两套环境的 bucket 名称与存储端点天然不同：
 * dev 指向宿主机 MinIO（9000），isolated 指向容器内 MinIO（19002）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.rag.export")
public class RagQueryExportProperties {

    /** 导出总开关：关闭后提交导出返回 10001（分页查询不受影响） */
    private boolean enabled = true;

    /** 单次导出最大行数（超过直接拒绝，不静默截断） */
    private int maxRows = 1000;

    /** 临时导出文件所在桶（与文档桶 kb-documents 物理隔离） */
    private String bucket = "kb-rag-export";

    /** 临时导出文件保留时长（小时）：到期后下载返回 30022，定时任务删除对象 */
    private long retentionHours = 72;

    /** 定时清理任务的 cron（默认每小时第 17 分钟） */
    private String cleanCron = "0 17 * * * ?";

    /** 单次清理最多删除的对象数（防止一次扫太多） */
    private int cleanBatchSize = 500;

    /** 导出查询允许的最大时间跨度（天，含首尾） */
    private int maxRangeDays = 90;

    /** 未指定时间时的默认跨度（天，含今天） */
    private int defaultRangeDays = 7;

    /** 导出 CSV 中 query 保留的最大长度（超出截断加省略号） */
    private int queryMaxLength = 200;

    /** 下载文件名中 traceId 的展示长度（截取前 N 位，避免文件名过长） */
    private int fileNameTraceLength = 12;
}
