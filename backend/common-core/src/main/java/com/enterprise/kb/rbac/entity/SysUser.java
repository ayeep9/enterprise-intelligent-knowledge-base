package com.enterprise.kb.rbac.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.enterprise.kb.common.entity.BaseEntity;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

import java.time.LocalDateTime;

/**
 * 系统用户实体，对应表 {@code sys_user}。
 *
 * <p>{@code password} 存放 BCrypt 哈希，任何接口都不得返回该字段。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@ToString(callSuper = true)
@TableName("sys_user")
public class SysUser extends BaseEntity {

    private static final long serialVersionUID = 1L;

    /** 登录名，全局唯一 */
    private String username;

    /** BCrypt 密码哈希（不参与序列化输出） */
    private String password;

    /** 昵称 / 姓名 */
    private String nickname;

    /** 邮箱 */
    private String email;

    /** 手机号 */
    private String phone;

    /** 头像地址 */
    private String avatar;

    /** 账号状态：1=启用，0=停用 */
    private Integer status;

    /** 最近一次登录时间 */
    private LocalDateTime lastLoginTime;

    /** 备注 */
    private String remark;

    /**
     * 逻辑删除时间：NULL 表示未删除，删除时写入当前时间（审计字段）。
     *
     * <p>真正决定登录名是否被占用的是数据库生成列 {@code alive_username}
     * （{@code IF(deleted = 0, username, NULL)}）与唯一索引
     * {@code uk_sys_user_alive_username(alive_username)}，见
     * {@code db/06-unique-key-logical-delete-sys.sql}。</p>
     */
    private LocalDateTime deleteTime;
}
