package com.enterprise.kb.infrastructure.mybatis;

import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.enterprise.kb.common.security.SecurityUtils;
import lombok.extern.slf4j.Slf4j;
import org.apache.ibatis.reflection.MetaObject;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * 审计字段自动填充。
 *
 * <p>插入时填充 {@code createTime/createBy} 与 {@code updateTime/updateBy}；
 * 更新时填充 {@code updateTime/updateBy}。当前操作人取自 Spring Security 上下文，
 * 未登录场景（如初始化脚本、定时任务）下留空，不抛异常。</p>
 *
 * <p>使用 {@code strictInsertFill / strictUpdateFill} 而非 {@code setFieldValByName}：
 * 前者只在该实体确实声明了对应字段时才填充，因此
 * {@code sys_user_role} 这类没有 updateTime 的关联表不会被误填。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class AuditMetaObjectHandler implements MetaObjectHandler {

    @Override
    public void insertFill(MetaObject metaObject) {
        LocalDateTime now = LocalDateTime.now();
        strictInsertFill(metaObject, "createTime", LocalDateTime.class, now);
        strictInsertFill(metaObject, "updateTime", LocalDateTime.class, now);
        Long userId = SecurityUtils.getCurrentUserIdOrNull();
        if (userId != null) {
            strictInsertFill(metaObject, "createBy", Long.class, userId);
            strictInsertFill(metaObject, "updateBy", Long.class, userId);
        }
    }

    @Override
    public void updateFill(MetaObject metaObject) {
        strictUpdateFill(metaObject, "updateTime", LocalDateTime.class, LocalDateTime.now());
        Long userId = SecurityUtils.getCurrentUserIdOrNull();
        if (userId != null) {
            strictUpdateFill(metaObject, "updateBy", Long.class, userId);
        }
    }
}
