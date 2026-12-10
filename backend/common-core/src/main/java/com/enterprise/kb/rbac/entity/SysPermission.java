package com.enterprise.kb.rbac.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.enterprise.kb.common.entity.BaseEntity;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

import java.time.LocalDateTime;

/**
 * 权限实体，对应表 {@code sys_permission}。
 *
 * <p>以树形组织：{@code parentId = 0} 为顶级菜单，其下挂按钮与接口权限点。
 * {@code permCode} 是 Spring Security 鉴权的实际依据（如 {@code kb:create}）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@ToString(callSuper = true)
@TableName("sys_permission")
public class SysPermission extends BaseEntity {

    private static final long serialVersionUID = 1L;

    /** 权限编码，如 kb:create（全局唯一） */
    private String permCode;

    /** 权限名称 */
    private String permName;

    /** 类型：MENU=菜单，BUTTON=按钮，API=接口 */
    private String type;

    /** 父权限ID，0 表示顶级 */
    private Long parentId;

    /** 前端路由地址（type=MENU 时使用） */
    private String path;

    /** 菜单图标 */
    private String icon;

    /** 排序值 */
    private Integer sort;

    /** 状态：1=启用，0=停用 */
    private Integer status;

    /**
     * 逻辑删除时间：NULL 表示未删除（审计字段）。
     *
     * <p>编码是否被占用由生成列 {@code alive_perm_code} 与唯一索引
     * {@code uk_sys_permission_alive_code} 决定，见 {@code db/06-unique-key-logical-delete-sys.sql}。</p>
     */
    private LocalDateTime deleteTime;
}
