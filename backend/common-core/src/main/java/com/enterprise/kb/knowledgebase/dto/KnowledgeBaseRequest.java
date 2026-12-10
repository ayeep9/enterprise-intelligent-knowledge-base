package com.enterprise.kb.knowledgebase.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

/**
 * 知识库创建 / 修改请求。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Schema(description = "知识库创建或修改请求")
public class KnowledgeBaseRequest {

    /** 知识库名称 */
    @Schema(description = "知识库名称", example = "企业制度库", requiredMode = Schema.RequiredMode.REQUIRED)
    @NotBlank(message = "知识库名称不能为空")
    @Size(max = 50, message = "知识库名称长度不能超过 50")
    private String name;

    /** 知识库描述 */
    @Schema(description = "知识库描述", example = "员工手册、假期与报销制度")
    @Size(max = 200, message = "知识库描述长度不能超过 200")
    private String description;

    /** 可见性：0=私有（仅成员可见），1=公开（全员可读） */
    @Schema(description = "可见性：0=私有，1=公开", example = "0")
    @Min(value = 0, message = "可见性只能是 0 或 1")
    @Max(value = 1, message = "可见性只能是 0 或 1")
    private Integer visibility;

    /**
     * 【P2-23】单文档最大快照数；{@code null} = 继承全局配置。
     *
     * <p>上限 1000 只是防呆（正常业务不会配到这么大）。</p>
     */
    @Schema(description = "单文档最大快照数，留空继承全局配置", example = "20")
    @Min(value = 1, message = "单文档最大快照数不能小于 1")
    @Max(value = 1000, message = "单文档最大快照数不能超过 1000")
    private Integer snapshotMaxCount;

    /** 【P2-23】快照保留天数；{@code null} = 继承全局配置 */
    @Schema(description = "快照保留天数，留空继承全局配置", example = "180")
    @Min(value = 1, message = "快照保留天数不能小于 1")
    @Max(value = 3650, message = "快照保留天数不能超过 3650")
    private Integer snapshotRetainDays;

    /** 【P2-23】是否开启文档快照：1=开启，0=关闭 */
    @Schema(description = "是否开启文档快照：1=开启，0=关闭", example = "1")
    @Min(value = 0, message = "快照开关只能是 0 或 1")
    @Max(value = 1, message = "快照开关只能是 0 或 1")
    private Integer snapshotEnabled;

    /**
     * 【P2-23】本次请求是否携带了快照策略（三个字段任一非空即为"携带"）。
     *
     * <p>为什么要这个判断：这三个字段是"可清空"的（清空 = 回落全局配置），
     * 而 MyBatis-Plus 的 {@code not_null} 更新策略写不了 NULL，服务层必须用显式 set 覆盖；
     * 但"请求完全没带这三个字段"时必须保持原值不动，
     * 否则任何一次普通改名都会把知识库已有的独立策略清掉。</p>
     *
     * @return true 表示请求包含快照策略
     */
    public boolean hasSnapshotPolicy() {
        return snapshotMaxCount != null || snapshotRetainDays != null || snapshotEnabled != null;
    }
}
