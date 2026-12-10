package com.enterprise.kb.rbac.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.enterprise.kb.common.entity.BaseEntity;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

import java.time.LocalDateTime;

/**
 * 角色实体，对应表 {@code sys_role}。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@ToString(callSuper = true)
@TableName("sys_role")
public class SysRole extends BaseEntity {

    private static final long serialVersionUID = 1L;

    /** 角色编码，如 ROLE_ADMIN（全局唯一） */
    private String roleCode;

    /** 角色名称 */
    private String roleName;

    /** 角色描述 */
    private String description;

    /** 排序值，越小越靠前 */
    private Integer sort;

    /** 状态：1=启用，0=停用 */
    private Integer status;

    /**
     * 逻辑删除时间：NULL 表示未删除（审计字段）。
     *
     * <p>编码是否被占用由生成列 {@code alive_role_code} 与唯一索引
     * {@code uk_sys_role_alive_code} 决定，见 {@code db/06-unique-key-logical-delete-sys.sql}。</p>
     */
    private LocalDateTime deleteTime;
}
