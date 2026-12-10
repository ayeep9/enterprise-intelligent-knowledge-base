package com.enterprise.kb.document.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 【P2-21】文档历史版本快照。
 *
 * <p><b>只增不改不删</b>：模块不提供任何修改/删除快照的接口，保证历史版本不可篡改。</p>
 *
 * <p><b>存什么</b>：快照时点的文档标题（{@code kb_document.file_name}）、完整文档文本
 * （由切片按 {@code chunk_index} 顺序拼接）、切片数量。<b>不存向量</b>——题目明确
 * "不存储向量，向量不回滚"，因此快照只用于"看历史 + 回滚文本"，不参与检索。</p>
 *
 * <p><b>版本号</b>：同一 {@code doc_id} 内自增，从 1 开始；由唯一索引
 * {@code uk_doc_version(doc_id, version)} 兜底防止并发写入产生重复版本。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@TableName("kb_doc_snapshot")
public class KbDocSnapshot {

    /** 主键（雪花ID） */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 关联文档ID（kb_document.id） */
    private Long docId;

    /** 所属知识库ID（冗余，权限下推与展示用） */
    private Long kbId;

    /** 版本号：同一 doc_id 内自增，从 1 开始 */
    private Integer version;

    /** 快照时点的文档标题 */
    private String docTitle;

    /** 快照时点的完整文档文本（不存向量） */
    private String docContent;

    /** 快照时点的切片数量 */
    private Integer chunkCount;

    /**
     * 操作人用户名。
     *
     * <p>按 P2-21 需求本列为 {@code VARCHAR}（项目其他表用 BIGINT 存用户ID），
     * 因此这里刻意不加 {@code @TableField(fill = INSERT)}：全局填充器按 Long 填充 {@code createBy}，
     * 类型不匹配会被跳过，不会覆盖这里写入的用户名。</p>
     */
    private String createBy;

    /** 创建时间（由全局填充器写入） */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;

    /** 备注（如"更新标题""回滚自 v2"） */
    private String remark;
}
