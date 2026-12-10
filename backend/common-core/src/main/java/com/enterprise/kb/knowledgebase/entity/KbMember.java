package com.enterprise.kb.knowledgebase.entity;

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
 * 知识库成员实体，对应表 {@code kb_member}。
 *
 * <p>主体可以是用户或角色：给角色授权后，该角色下所有用户自动获得对应权限。
 * 检索时据此换算出当前用户可见的 {@code kbId} 列表，作为 Milvus 标量过滤条件下推，
 * 实现「在向量库层面完成数据隔离」而不是查完再过滤。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@ToString
@TableName("kb_member")
public class KbMember implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 主体类型：USER=用户 */
    public static final String SUBJECT_USER = "USER";

    /** 主体类型：ROLE=角色 */
    public static final String SUBJECT_ROLE = "ROLE";

    /** 权限级别：只读 */
    public static final String PERM_READ = "READ";

    /** 权限级别：可写 */
    public static final String PERM_WRITE = "WRITE";

    /** 权限级别：管理 */
    public static final String PERM_ADMIN = "ADMIN";

    /** 主键（雪花ID） */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 知识库ID */
    private Long kbId;

    /** 主体类型：USER / ROLE */
    private String subjectType;

    /** 主体ID（用户ID或角色ID） */
    private Long subjectId;

    /** 权限级别：READ / WRITE / ADMIN */
    private String perm;

    /** 创建时间 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;

    /** 创建人ID */
    @TableField(fill = FieldFill.INSERT)
    private Long createBy;

    /** 更新时间 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;

    /** 更新人ID */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private Long updateBy;
}
