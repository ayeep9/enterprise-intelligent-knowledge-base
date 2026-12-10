package com.enterprise.kb.knowledgebase.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.enterprise.kb.common.entity.BaseEntity;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

import java.time.LocalDateTime;

/**
 * 知识库实体，对应表 {@code kb_knowledge_base}。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@ToString(callSuper = true)
@TableName("kb_knowledge_base")
public class KnowledgeBase extends BaseEntity {

    private static final long serialVersionUID = 1L;

    /** 知识库名称 */
    private String name;

    /** 知识库描述 */
    private String description;

    /** 封面图地址 */
    private String cover;

    /** 所有者用户ID */
    private Long ownerId;

    /** 可见性：0=私有（仅成员可见），1=公开（全员可读） */
    private Integer visibility;

    /** 文档数量（冗余计数） */
    private Integer docCount;

    /** 切片数量（冗余计数） */
    private Integer chunkCount;

    /** 状态：1=正常，0=停用 */
    private Integer status;

    /**
     * 【P2-23】单文档最大快照数；{@code null} 表示继承全局配置
     * （{@code kb.doc.snapshot.max-count-per-doc}）。
     */
    private Integer snapshotMaxCount;

    /**
     * 【P2-23】快照保留天数；{@code null} 表示继承全局配置
     * （{@code kb.doc.snapshot.retain-days}）。
     */
    private Integer snapshotRetainDays;

    /**
     * 【P2-23】是否开启文档快照：1=开启（默认），0=关闭。
     *
     * <p>关闭后该知识库下<b>所有文档更新都不生成任何快照</b>（回滚同样遵循该开关）。</p>
     */
    private Integer snapshotEnabled;

    /**
     * 逻辑删除时间：NULL 表示未删除，删除时写入当前时间。
     *
     * <p>审计字段，与逻辑删除标记 {@code deleted} 在同一事务、同一条 UPDATE 中写入。
     * 真正决定"名称是否被占用"的是数据库生成列 {@code alive_name}
     * （{@code IF(deleted = 0, name, NULL)}）与唯一索引
     * {@code uk_kb_owner_alive_name(owner_id, alive_name)}，见
     * {@code db/05-unique-key-logical-delete.sql}。</p>
     */
    private LocalDateTime deleteTime;
}
