package com.enterprise.kb.parse.dto;

import com.enterprise.kb.parse.entity.KbDocumentParseDl;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;

/**
 * 【P2-16】解析死信列表/详情响应。
 *
 * <p>死信是"自动重试已经放弃"的现场，因此这里必须完整给出
 * 失败原因与堆栈（{@code errorMsg + errorStack}），以及"试了多少次/上限多少"，
 * 运维才能判断是文档本身有问题（扫描件/加密文件）还是环境问题（对象存储不可用）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
public class ParseDlResponse {

    /** 死信ID */
    private final Long id;

    /** 原任务ID */
    private final Long taskId;

    /** 文档ID */
    private final Long docId;

    /** 文档名称（文档已删除时为空） */
    private final String docName;

    /** 知识库ID */
    private final Long kbId;

    /** 知识库名称（知识库已删除时为空） */
    private final String kbName;

    /** 进入死信时已重试次数 */
    private final Integer retryCount;

    /** 进入死信时的最大重试次数 */
    private final Integer maxRetry;

    /** 失败原因 */
    private final String errorMsg;

    /** 失败堆栈（完整现场） */
    private final String errorStack;

    /** 创建时间 */
    private final LocalDateTime createTime;

    /** 更新时间 */
    private final LocalDateTime updateTime;

    /**
     * 实体转响应。
     *
     * @param entity  死信实体
     * @param docName 文档名称（可空）
     * @param kbName  知识库名称（可空）
     * @return 响应对象
     */
    public static ParseDlResponse of(KbDocumentParseDl entity, String docName, String kbName) {
        return ParseDlResponse.builder()
                .id(entity.getId())
                .taskId(entity.getTaskId())
                .docId(entity.getDocId())
                .docName(docName)
                .kbId(entity.getKbId())
                .kbName(kbName)
                .retryCount(entity.getRetryCount())
                .maxRetry(entity.getMaxRetry())
                .errorMsg(entity.getErrorMsg())
                .errorStack(entity.getErrorStack())
                .createTime(entity.getCreateTime())
                .updateTime(entity.getUpdateTime())
                .build();
    }
}
