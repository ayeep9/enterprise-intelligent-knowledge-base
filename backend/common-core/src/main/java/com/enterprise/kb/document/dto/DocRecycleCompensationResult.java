package com.enterprise.kb.document.dto;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * 【P6-03 任务 1.3】回收站单条文档"向量补偿"结果。
 *
 * <p>为什么需要人工补偿入口：软删除时向量清理是 best-effort（Milvus 抖动就落死信），
 * 若死信补偿任务因为归档/锁冲突没跑到，这篇文档的向量会一直留在集合里。
 * 运维需要一个"只针对这一篇、立刻重试一次"的动作，而不是整库重跑或手工拼 curl。</p>
 *
 * <p>字段刻意保持少量：调用方只需要知道"清没清掉、有多少切片、下一步看哪里"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class DocRecycleCompensationResult {

    /** 文档ID */
    private Long documentId;

    /** 所属知识库ID */
    private Long kbId;

    /** 本次涉及的切片数 */
    private int chunkCount;

    /** 向量是否已清理成功 */
    private boolean vectorDeleted;

    /** 结果说明（成功=可复核；失败=已写死信，指向补偿任务） */
    private String message;
}
