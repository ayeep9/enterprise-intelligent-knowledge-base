package com.enterprise.kb.document.dto;

import lombok.Builder;
import lombok.Getter;

import java.util.List;

/**
 * 【P2-25】快照对比响应。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
public class DocSnapshotCompareResponse {

    /** 文档ID */
    private final Long docId;

    /** 知识库ID */
    private final Long kbId;

    /** 左版本（通常较旧）元信息 */
    private final DocSnapshotCompareSide left;

    /** 右版本（通常较新）元信息 */
    private final DocSnapshotCompareSide right;

    /** diff 分段（按文档顺序：不变 / 删除 / 新增交错） */
    private final List<DiffSegment> segments;

    /** 参与对比的字符总数（左右之和，截断后） */
    private final int totalChars;

    /** 是否存在截断（任一侧超限） */
    private final boolean truncated;

    /** 分段统计：新增段数 */
    private final int addedCount;

    /** 分段统计：删除段数 */
    private final int removedCount;

    /** 分段统计：不变段数 */
    private final int unchangedCount;

    /** 提示信息（如截断提示） */
    private final String message;
}
