package com.enterprise.kb.document.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 文档切片实体，对应表 {@code kb_chunk}。
 *
 * <p>不继承 {@code BaseEntity}：切片是<b>派生数据</b>，文档重新解析时会整批
 * 物理替换，逻辑删除只会让表无限膨胀、并给每次检索都加上无谓的过滤条件。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@ToString(exclude = "content")
@TableName("kb_chunk")
public class KbChunk implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 向量化状态：待向量化（阶段5 使用） */
    public static final int VECTOR_STATUS_PENDING = 0;

    /** 向量化状态：已向量化 */
    public static final int VECTOR_STATUS_DONE = 1;

    /** 向量化状态：向量化失败 */
    public static final int VECTOR_STATUS_FAILED = 2;

    /** 主键（雪花ID） */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 所属文档ID */
    private Long docId;

    /** 所属知识库ID（冗余字段，便于按库检索与权限下推） */
    private Long kbId;

    /** 文档内切片序号，从 0 开始 */
    private Integer chunkIndex;

    /** 切片正文 */
    private String content;

    /** 正文字符数 */
    private Integer contentLength;

    /** 在归一化全文中的起始字符偏移（含） */
    private Integer charStart;

    /** 在归一化全文中的结束字符偏移（不含） */
    private Integer charEnd;

    /** 估算 token 数 */
    private Integer tokenCount;

    /** 向量化状态：0=待向量化，1=已向量化，2=失败 */
    private Integer vectorStatus;

    /** 创建时间 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;

    /** 更新时间 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;

    /** 创建人ID */
    @TableField(fill = FieldFill.INSERT)
    private Long createBy;

    /** 更新人ID */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private Long updateBy;
}
