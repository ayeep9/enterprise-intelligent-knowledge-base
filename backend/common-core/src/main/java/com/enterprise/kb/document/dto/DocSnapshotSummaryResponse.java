package com.enterprise.kb.document.dto;

import com.enterprise.kb.document.entity.KbDocSnapshot;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;

/**
 * 【P2-21】历史版本列表项（摘要，不含完整正文）。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
public class DocSnapshotSummaryResponse {

    /** 内容摘要长度（字符） */
    private static final int PREVIEW_LENGTH = 80;

    /** 快照ID */
    private final Long id;

    /** 文档ID */
    private final Long docId;

    /** 知识库ID */
    private final Long kbId;

    /** 版本号 */
    private final Integer version;

    /** 文档标题 */
    private final String docTitle;

    /** 内容摘要（前 {@value #PREVIEW_LENGTH} 字符，超长以 … 结尾） */
    private final String contentPreview;

    /** 切片数量 */
    private final Integer chunkCount;

    /** 操作人用户名 */
    private final String createBy;

    /** 创建时间 */
    private final LocalDateTime createTime;

    /** 备注 */
    private final String remark;

    /**
     * 由实体构建列表项（正文只取摘要）。
     *
     * @param entity 快照实体
     * @return 列表项
     */
    public static DocSnapshotSummaryResponse of(KbDocSnapshot entity) {
        return DocSnapshotSummaryResponse.builder()
                .id(entity.getId())
                .docId(entity.getDocId())
                .kbId(entity.getKbId())
                .version(entity.getVersion())
                .docTitle(entity.getDocTitle())
                .contentPreview(preview(entity.getDocContent()))
                .chunkCount(entity.getChunkCount())
                .createBy(entity.getCreateBy())
                .createTime(entity.getCreateTime())
                .remark(entity.getRemark())
                .build();
    }

    /**
     * 生成正文摘要（换行折叠为空格）。
     *
     * @param content 完整正文
     * @return 摘要文本
     */
    public static String preview(String content) {
        if (content == null || content.isBlank()) {
            return "";
        }
        String flat = content.replaceAll("\\s+", " ").strip();
        return flat.length() <= PREVIEW_LENGTH ? flat : flat.substring(0, PREVIEW_LENGTH) + "…";
    }
}
