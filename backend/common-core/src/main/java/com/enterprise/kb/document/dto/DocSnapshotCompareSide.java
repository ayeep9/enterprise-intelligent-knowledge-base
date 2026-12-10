package com.enterprise.kb.document.dto;

import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;

/**
 * 【P2-25】快照对比中"一侧"的元信息（左版本或右版本）。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
public class DocSnapshotCompareSide {

    /** 快照ID */
    private final Long snapshotId;

    /** 版本号 */
    private final Integer version;

    /** 该版本的文档标题 */
    private final String docTitle;

    /** 创建人 */
    private final String createBy;

    /** 创建时间 */
    private final LocalDateTime createTime;

    /** 切片数量 */
    private final Integer chunkCount;

    /** 备注 */
    private final String remark;

    /** 参与对比的字符数（截断后） */
    private final int charCount;

    /** 原始字符数（截断前） */
    private final int originalCharCount;

    /** 该侧是否被截断 */
    private final boolean truncated;
}
