package com.enterprise.kb.document.dto;

import com.enterprise.kb.document.entity.KbDocument;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;

/**
 * 【P2-13】文档回收站条目（列表与详情共用）。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
public class DocRecycleItemResponse {

    /** 文档ID */
    private final Long id;

    /** 所属知识库ID */
    private final Long kbId;

    /** 所属知识库名称（知识库已删除时为 null） */
    private final String kbName;

    /** 所属知识库是否已被删除（true 时该文档不允许恢复） */
    private final boolean kbDeleted;

    /** 文档名称 */
    private final String fileName;

    /** 扩展名 */
    private final String fileExt;

    /** 文件大小（字节） */
    private final Long fileSize;

    /** 文件 MD5 */
    private final String fileMd5;

    /** 文档状态（解析状态） */
    private final Integer status;

    /** 上传人 */
    private final Long uploaderId;

    /** 创建时间 */
    private final LocalDateTime createTime;

    /**
     * 删除时间（【P6-02/D7】优先取 {@code delete_time}）。
     *
     * <p>{@code kb_document.delete_time} 由 42 号迁移新增，软删除时写入；
     * 迁移前的历史数据在迁移里已用 {@code update_time} 回填，因此这里再做一次兜底，
     * 保证新老数据都能给出有意义的"删除时间"。</p>
     */
    private final LocalDateTime deleteTime;

    /** 删除人（由 {@code update_by} 提供；软删除走 update 语句会刷新该字段） */
    private final Long deleteBy;

    /**
     * 由实体构建响应。
     *
     * @param entity    文档实体（已逻辑删除）
     * @param kbName    所属知识库名称（可空）
     * @param kbDeleted 知识库是否已被逻辑删除
     * @return 响应对象
     */
    public static DocRecycleItemResponse of(KbDocument entity, String kbName, boolean kbDeleted) {
        return DocRecycleItemResponse.builder()
                .id(entity.getId())
                .kbId(entity.getKbId())
                .kbName(kbName)
                .kbDeleted(kbDeleted)
                .fileName(entity.getFileName())
                .fileExt(entity.getFileExt())
                .fileSize(entity.getFileSize())
                .fileMd5(entity.getFileMd5())
                .status(entity.getStatus())
                .uploaderId(entity.getUploaderId())
                .createTime(entity.getCreateTime())
                .deleteTime(entity.getDeleteTime() == null ? entity.getUpdateTime() : entity.getDeleteTime())
                .deleteBy(entity.getUpdateBy())
                .build();
    }
}
