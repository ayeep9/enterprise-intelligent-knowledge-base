package com.enterprise.kb.document.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.util.unit.DataSize;

/**
 * 【P2-24】文档快照导出配置，对应 {@code kb.doc.snapshot.export.*}。
 *
 * <p>只影响"导出文件里能看到多少内容"，不截断数据库中的快照本身——
 * 快照是只读事实，导出只是把它渲染成 markdown。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.doc.snapshot.export")
public class DocSnapshotExportProperties {

    /**
     * 单个快照导出的最大正文体积（默认 5MB）。
     *
     * <p>超过则在 UTF-8 字符边界处截断，并在 markdown 头部与末尾标注"已截断 + 原始体积"，
     * 保证：① 单个请求的内存与响应体有上界；② 使用者能立刻看出内容不完整，而不是拿到半截正文却不知道。</p>
     */
    private DataSize maxSnapshotSize = DataSize.ofMegabytes(5);

    /**
     * 生效的最大字节数（至少 1KB，避免把配置写成 0 导致导出全是空文件）。
     *
     * @return 字节数
     */
    public long effectiveMaxBytes() {
        long bytes = maxSnapshotSize == null ? DataSize.ofMegabytes(5).toBytes() : maxSnapshotSize.toBytes();
        return Math.max(1024L, bytes);
    }
}
