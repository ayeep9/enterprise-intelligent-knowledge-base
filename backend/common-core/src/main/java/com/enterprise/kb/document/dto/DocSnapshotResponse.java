package com.enterprise.kb.document.dto;

import com.enterprise.kb.document.entity.KbDocSnapshot;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;

/**
 * 【P2-21】历史版本详情（含完整正文）。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
public class DocSnapshotResponse {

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

    /** 完整正文 */
    private final String docContent;

    /** 切片数量 */
    private final Integer chunkCount;

    /** 操作人用户名 */
    private final String createBy;

    /** 创建时间 */
    private final LocalDateTime createTime;

    /** 备注 */
    private final String remark;

    /**
     * 由实体构建详情。
     *
     * @param entity 快照实体
     * @return 详情
     */
    public static DocSnapshotResponse of(KbDocSnapshot entity) {
        return DocSnapshotResponse.builder()
                .id(entity.getId())
                .docId(entity.getDocId())
                .kbId(entity.getKbId())
                .version(entity.getVersion())
                .docTitle(entity.getDocTitle())
                .docContent(entity.getDocContent())
                .chunkCount(entity.getChunkCount())
                .createBy(entity.getCreateBy())
                .createTime(entity.getCreateTime())
                .remark(entity.getRemark())
                .build();
    }
}
