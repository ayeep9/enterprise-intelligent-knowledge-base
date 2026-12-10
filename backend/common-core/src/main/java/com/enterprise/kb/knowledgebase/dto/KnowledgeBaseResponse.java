package com.enterprise.kb.knowledgebase.dto;

import com.enterprise.kb.knowledgebase.entity.KnowledgeBase;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;

/**
 * 知识库响应。
 *
 * <p>字段与前端 `types/knowledgebase.ts` 的 `KnowledgeBase` 一一对应；
 * 只暴露知识库自身的元数据，不含成员与文档明细（那些有各自的接口）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
@Schema(description = "知识库信息")
public class KnowledgeBaseResponse {

    /** 知识库ID */
    private final Long id;

    /** 名称 */
    private final String name;

    /** 描述 */
    private final String description;

    /** 封面图地址 */
    private final String cover;

    /** 所有者用户ID */
    private final Long ownerId;

    /** 可见性：0=私有，1=公开 */
    private final Integer visibility;

    /** 文档数量 */
    private final Integer docCount;

    /** 切片数量 */
    private final Integer chunkCount;

    /** 状态：1=正常，0=停用 */
    private final Integer status;

    /** 【P2-23】单文档最大快照数；null = 继承全局配置 */
    private final Integer snapshotMaxCount;

    /** 【P2-23】快照保留天数；null = 继承全局配置 */
    private final Integer snapshotRetainDays;

    /** 【P2-23】是否开启文档快照：1=开启，0=关闭 */
    private final Integer snapshotEnabled;

    /** 创建时间 */
    private final LocalDateTime createTime;

    /** 更新时间 */
    private final LocalDateTime updateTime;

    /**
     * 由实体构建响应。
     *
     * @param entity 知识库实体
     * @return 响应对象
     */
    public static KnowledgeBaseResponse of(KnowledgeBase entity) {
        return of(entity, null);
    }

    /**
     * 【P2-07】由实体构建响应，并允许覆盖文档计数。
     *
     * <p>文档计数改为"Redis 累加 + 定时落库"后存在短暂不一致，
     * 查询侧优先取 Redis 值；Redis 无计数时传 {@code null} 回退数据库值。</p>
     *
     * @param entity          知识库实体
     * @param docCountOverride Redis 中的文档计数；null=使用数据库值
     * @return 响应对象
     */
    public static KnowledgeBaseResponse of(KnowledgeBase entity, Integer docCountOverride) {
        return KnowledgeBaseResponse.builder()
                .id(entity.getId())
                .name(entity.getName())
                .description(entity.getDescription())
                .cover(entity.getCover())
                .ownerId(entity.getOwnerId())
                .visibility(entity.getVisibility())
                .docCount(docCountOverride == null ? entity.getDocCount() : docCountOverride)
                .chunkCount(entity.getChunkCount())
                .status(entity.getStatus())
                .snapshotMaxCount(entity.getSnapshotMaxCount())
                .snapshotRetainDays(entity.getSnapshotRetainDays())
                .snapshotEnabled(entity.getSnapshotEnabled())
                .createTime(entity.getCreateTime())
                .updateTime(entity.getUpdateTime())
                .build();
    }
}
