package com.enterprise.kb.knowledgebase.dto;

import com.enterprise.kb.knowledgebase.entity.KnowledgeBase;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;

/**
 * 【P2-12】回收站知识库条目（列表与详情共用）。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
public class KbRecycleItemResponse {

    /** 知识库ID */
    private final Long id;

    /** 名称 */
    private final String name;

    /** 描述 */
    private final String description;

    /** 所有者ID */
    private final Long ownerId;

    /** 可见性 */
    private final Integer visibility;

    /** 数据库记录的文档计数（快照值，仅供参考） */
    private final Integer docCount;

    /** 创建时间 */
    private final LocalDateTime createTime;

    /** 更新时间 */
    private final LocalDateTime updateTime;

    /** 删除时间（逻辑删除时间） */
    private final LocalDateTime deleteTime;

    /**
     * 删除人。
     *
     * <p><b>如实说明</b>：{@code kb_knowledge_base} 表没有 {@code delete_by} 列，
     * 因此这里返回"最后操作人"（{@code update_by}）——删除动作会同时刷新该字段，
     * 语义上等价于删除人。</p>
     */
    private final Long deleteBy;

    /** 存活文档行数（恢复时会用它校正计数） */
    private final Long aliveDocCount;

    /** 已逻辑删除文档行数（级联删除留下的元数据） */
    private final Long deletedDocCount;

    /**
     * 由实体构建响应。
     *
     * @param entity          知识库实体（已逻辑删除）
     * @param aliveDocCount   存活文档行数
     * @param deletedDocCount 已删除文档行数
     * @return 响应对象
     */
    public static KbRecycleItemResponse of(KnowledgeBase entity, long aliveDocCount, long deletedDocCount) {
        return KbRecycleItemResponse.builder()
                .id(entity.getId())
                .name(entity.getName())
                .description(entity.getDescription())
                .ownerId(entity.getOwnerId())
                .visibility(entity.getVisibility())
                .docCount(entity.getDocCount())
                .createTime(entity.getCreateTime())
                .updateTime(entity.getUpdateTime())
                .deleteTime(entity.getDeleteTime())
                .deleteBy(entity.getUpdateBy())
                .aliveDocCount(aliveDocCount)
                .deletedDocCount(deletedDocCount)
                .build();
    }
}
