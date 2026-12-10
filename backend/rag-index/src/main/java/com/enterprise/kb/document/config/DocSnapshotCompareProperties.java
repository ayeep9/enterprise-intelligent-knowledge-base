package com.enterprise.kb.document.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 【P2-25】文档快照对比配置，对应 {@code kb.doc.snapshot.compare.*}。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.doc.snapshot.compare")
public class DocSnapshotCompareProperties {

    /**
     * 参与 diff 的单侧最大字符数（默认 10000）。
     *
     * <p>为什么要有上限：diff 是 O(n×m) 的段落匹配，且响应体要一次性返回给前端渲染。
     * 快照正文最长可达 MB 级（P2-21 允许 MEDIUMTEXT），不设上限时一次对比就可能
     * 吃掉大量 CPU 与内存、并把前端卡死。超限时**按字符截断**（不是字节），
     * 并在响应里标记 {@code truncated=true}，提示前端引导用户改用导出查看完整版本。</p>
     */
    private int maxLength = 10000;

    /**
     * 生效的单侧最大字符数（至少 100，避免配置成 0 导致对比结果永远为空）。
     *
     * @return 字符数上限
     */
    public int effectiveMaxLength() {
        return Math.max(100, maxLength);
    }
}
