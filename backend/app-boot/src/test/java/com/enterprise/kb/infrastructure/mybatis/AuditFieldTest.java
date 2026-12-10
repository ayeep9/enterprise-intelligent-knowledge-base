package com.enterprise.kb.infrastructure.mybatis;

import com.enterprise.kb.common.security.LoginUser;
import com.enterprise.kb.rbac.dto.UserCreateRequest;
import com.enterprise.kb.rbac.entity.SysUser;
import com.enterprise.kb.rbac.service.SysUserService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 审计字段自动填充测试。
 *
 * <p>验证 {@link AuditMetaObjectHandler} 能正确写入 createTime / createBy，
 * 且未登录场景下不报错——这是阶段 4 异步任务写库时的前置保障。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest
@Transactional
@org.junit.jupiter.api.Tag("integration")
class AuditFieldTest {

    private static final long ADMIN_USER_ID = 1L;

    @Autowired
    private SysUserService sysUserService;

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("登录状态下新增数据应自动填充创建人与创建时间")
    void shouldFillAuditFieldsWhenAuthenticated() {
        mockLogin(ADMIN_USER_ID, "admin");

        Long userId = sysUserService.createUser(buildRequest("audit_user_a"));
        SysUser saved = sysUserService.getById(userId);

        assertThat(saved.getCreateTime()).isNotNull();
        assertThat(saved.getUpdateTime()).isNotNull();
        assertThat(saved.getCreateBy()).isEqualTo(ADMIN_USER_ID);
        assertThat(saved.getUpdateBy()).isEqualTo(ADMIN_USER_ID);
        assertThat(saved.getDeleted()).isNull(); // select=false，不回传逻辑删除标记
    }

    @Test
    @DisplayName("未登录状态下新增数据不应抛异常，创建人留空")
    void shouldNotFailWithoutAuthentication() {
        SecurityContextHolder.clearContext();

        Long userId = sysUserService.createUser(buildRequest("audit_user_b"));
        SysUser saved = sysUserService.getById(userId);

        assertThat(saved.getCreateTime()).isNotNull();
        assertThat(saved.getCreateBy()).isNull();
    }

    @Test
    @DisplayName("更新时应刷新 updateTime 与 updateBy")
    void shouldFillUpdateFields() {
        mockLogin(ADMIN_USER_ID, "admin");
        Long userId = sysUserService.createUser(buildRequest("audit_user_c"));

        SysUser update = new SysUser();
        update.setId(userId);
        update.setNickname("改名后");
        sysUserService.updateById(update);

        SysUser updated = sysUserService.getById(userId);
        assertThat(updated.getNickname()).isEqualTo("改名后");
        assertThat(updated.getUpdateTime()).isAfterOrEqualTo(updated.getCreateTime());
    }

    /**
     * 构造新增用户请求。
     *
     * @param username 登录名
     * @return 请求对象
     */
    private UserCreateRequest buildRequest(String username) {
        UserCreateRequest request = new UserCreateRequest();
        request.setUsername(username);
        request.setPassword("123456");
        request.setNickname("审计测试用户");
        request.setRoleIds(List.of(3L));
        return request;
    }

    /**
     * 手工写入安全上下文，模拟已登录。
     *
     * @param userId   用户ID
     * @param username 登录名
     */
    private void mockLogin(Long userId, String username) {
        LoginUser loginUser = new LoginUser(userId, username, null, "测试", 1,
                List.of("ROLE_ADMIN"), List.of("system:user:create"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(loginUser, null, loginUser.getAuthorities()));
    }
}
