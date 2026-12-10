package com.enterprise.kb.document.dto;

import lombok.Builder;
import lombok.Getter;

/**
 * 【P2-21】回滚结果。
 *
 * <p>刻意带上 {@code docId}：除了给前端提示，它也让审计切面（P2-20）能从这个返回值里
 * 自动提取文档维度，回滚动作因此同样带上 {@code doc_id}/{@code kb_id} 审计字段。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
public class DocSnapshotRestoreResponse {

    /** 文档ID */
    private final Long docId;

    /** 知识库ID */
    private final Long kbId;

    /** 回滚来源版本号 */
    private final Integer restoredFromVersion;

    /**
     * 回滚后产生的新版本号。
     *
     * <p>{@code null} 表示**未产生新版本**：当前文档内容与目标快照完全一致，
     * 属于幂等重放（见 {@code DocSnapshotService#restoreSnapshot}）。</p>
     */
    private final Integer newVersion;

    /** 是否真的改动了文档（false = 内容已一致，无需回滚） */
    private final boolean changed;

    /** 回滚后的文档标题 */
    private final String docTitle;

    /** 回滚后的切片数量 */
    private final Integer chunkCount;

    /** 提示信息 */
    private final String message;
}
