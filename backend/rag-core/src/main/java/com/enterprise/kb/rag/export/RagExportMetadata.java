package com.enterprise.kb.rag.export;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 【P3-15】临时导出文件的元信息（<b>存 Redis，不建表</b>）。
 *
 * <p><b>为什么元信息不写在对象存储的 user-metadata 里</b>：下载校验要在"取对象之前"
 * 就判断归属与过期（过期要能给出 30022 而不是读一个已经不存在的流）；Redis 读一次
 * 就能拿到结构化元信息，比 statObject + 解析 metadata 便宜，也更容易在单测里替换。</p>
 *
 * <p><b>为什么 key 带 TTL</b>：清理任务只负责删 MinIO 对象；Redis key 的 TTL 比保留期
 * 更长（{@code retention-hours} + {@value RagExportStore#META_GRACE_HOURS} 小时），
 * 因此"过期但对象还在"的窗口内仍能返回 30022，超过宽限期才彻底查不到（30021）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RagExportMetadata {

    /** 导出任务ID（下载凭据） */
    private String exportId;

    /** 发起导出的用户ID（下载时校验归属） */
    private Long userId;

    /** 下载展示文件名 */
    private String fileName;

    /** 对象键（MinIO 内的相对路径） */
    private String objectKey;

    /** 导出行数 */
    private Integer rowCount;

    /** 文件字节数 */
    private Long byteSize;

    /** 生成时间 */
    private LocalDateTime createdAt;

    /** 过期时间 */
    private LocalDateTime expiresAt;

    /**
     * 是否已过期。
     *
     * @param now 当前时间
     * @return true=已过期
     */
    public boolean expiredAt(LocalDateTime now) {
        return expiresAt != null && now != null && now.isAfter(expiresAt);
    }
}
