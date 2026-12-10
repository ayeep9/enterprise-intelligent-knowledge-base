package com.enterprise.kb.common.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 实体基类：统一主键、审计字段与逻辑删除标记。
 *
 * <p>约定：</p>
 * <ul>
 *     <li>主键由 MyBatis-Plus 雪花算法生成（{@link IdType#ASSIGN_ID}），数据库不做自增</li>
 *     <li>{@code createTime/updateTime/createBy/updateBy} 由 {@code AuditMetaObjectHandler} 自动填充</li>
 *     <li>{@code deleted} 由 {@link TableLogic} 接管，查询自动追加 {@code deleted = 0}，删除转为 UPDATE</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@ToString
public abstract class BaseEntity implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 主键（雪花ID） */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 创建时间，插入时自动填充 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;

    /** 更新时间，插入与更新时自动填充 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;

    /** 创建人ID，插入时自动填充（取自当前登录用户） */
    @TableField(fill = FieldFill.INSERT)
    private Long createBy;

    /** 更新人ID，插入与更新时自动填充 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private Long updateBy;

    /** 逻辑删除标记：0=正常，1=已删除。查询时自动过滤，不返回给前端 */
    @TableLogic
    @TableField(select = false)
    private Integer deleted;
}
