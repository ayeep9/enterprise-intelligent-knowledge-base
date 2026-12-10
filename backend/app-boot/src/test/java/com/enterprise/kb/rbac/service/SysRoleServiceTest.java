package com.enterprise.kb.rbac.service;

import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.rbac.dto.RoleResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 角色与权限服务测试。
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest
@org.junit.jupiter.api.Tag("integration")
class SysRoleServiceTest {

    /** 初始化数据中的固定ID */
    private static final long ROLE_KB_VIEWER_ID = 3L;
    private static final long PERM_KB_LIST_ID = 21L;
    private static final long PERM_DOC_LIST_ID = 31L;

    @Autowired
    private SysRoleService sysRoleService;

    @Autowired
    private SysPermissionService sysPermissionService;

    @Test
    @DisplayName("查询角色应返回三个内置角色，并带上已分配的权限ID")
    void listRolesShouldReturnBuiltInRoles() {
        List<RoleResponse> roles = sysRoleService.listRoles();

        assertThat(roles).hasSize(3);
        assertThat(roles).extracting(RoleResponse::getRoleCode)
                .containsExactly("ROLE_ADMIN", "ROLE_KB_MANAGER", "ROLE_KB_VIEWER");

        RoleResponse admin = roles.stream()
                .filter(role -> "ROLE_ADMIN".equals(role.getRoleCode()))
                .findFirst().orElseThrow();
        // 22 = 4 菜单 + 16 阶段2 接口权限 + doc:parse（阶段4）+ kb:search（阶段5）
        // 用"至少"而非精确值：后续阶段会继续新增权限点（如 P2-03 的 vector:dl:* 并授予管理员），
        // 精确计数会让每次扩展都误报失败。
        assertThat(admin.getPermissionIds()).hasSizeGreaterThanOrEqualTo(22);

        RoleResponse viewer = roles.stream()
                .filter(role -> "ROLE_KB_VIEWER".equals(role.getRoleCode()))
                .findFirst().orElseThrow();
        // 7 = 3 菜单 + kb:list + doc:list + chat:ask + kb:search
        assertThat(viewer.getPermissionIds()).hasSize(7);
    }

    @Test
    @DisplayName("权限树应包含 4 个顶级菜单，系统管理菜单下挂 7 个接口权限")
    void permissionTreeShouldBeStructured() {
        var tree = sysPermissionService.listTree();

        // 顶级权限点会随阶段推进增加（P2-03 新增 vector:dl:list / vector:dl:retry 两个顶级接口权限），
        // 因此断言"至少包含 4 个内置菜单"，并逐个校验菜单编码存在。
        assertThat(tree).hasSizeGreaterThanOrEqualTo(4);
        assertThat(tree).extracting(node -> node.getPermCode())
                .contains("menu:system", "menu:kb", "menu:doc", "menu:chat");

        var systemMenu = tree.stream()
                .filter(node -> "menu:system".equals(node.getPermCode()))
                .findFirst().orElseThrow();
        // 系统管理下的接口权限会随阶段推进增加：
        // P2-26 新增 async:task:list / async:task:cancel（异步任务中心）→ 9 个；
        // P2-27 新增 async:msg:list / async:msg:read（任务告警消息）→ 11 个。
        assertThat(systemMenu.getChildren()).hasSize(11);
        assertThat(systemMenu.getChildren()).extracting(node -> node.getPermCode())
                .contains("system:user:list", "system:role:assign");
    }

    @Test
    @DisplayName("给角色分配权限应全量覆盖原有权限")
    @Transactional
    void assignPermissionsShouldReplaceAll() {
        sysRoleService.assignPermissions(ROLE_KB_VIEWER_ID, List.of(PERM_KB_LIST_ID, PERM_DOC_LIST_ID));

        RoleResponse viewer = sysRoleService.listRoles().stream()
                .filter(role -> role.getId().equals(ROLE_KB_VIEWER_ID))
                .findFirst().orElseThrow();
        assertThat(viewer.getPermissionIds())
                .containsExactlyInAnyOrder(PERM_KB_LIST_ID, PERM_DOC_LIST_ID);
    }

    @Test
    @DisplayName("传空列表应清空角色全部权限")
    @Transactional
    void assignEmptyPermissionsShouldClearAll() {
        sysRoleService.assignPermissions(ROLE_KB_VIEWER_ID, List.of());

        RoleResponse viewer = sysRoleService.listRoles().stream()
                .filter(role -> role.getId().equals(ROLE_KB_VIEWER_ID))
                .findFirst().orElseThrow();
        assertThat(viewer.getPermissionIds()).isEmpty();
    }

    @Test
    @DisplayName("分配不存在的权限应返回 20010，且原有权限分毫不动")
    void assignNotExistPermissionShouldKeepOriginal() {
        assertThatThrownBy(() -> sysRoleService.assignPermissions(ROLE_KB_VIEWER_ID, List.of(99999999L)))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.PERMISSION_NOT_FOUND.getCode());

        // 服务实现采用"先校验后删除"，因此校验失败时根本不会执行删除，原权限自然保留
        RoleResponse viewer = sysRoleService.listRoles().stream()
                .filter(role -> role.getId().equals(ROLE_KB_VIEWER_ID))
                .findFirst().orElseThrow();
        assertThat(viewer.getPermissionIds()).hasSize(7);
    }

    @Test
    @DisplayName("给不存在的角色分配权限应返回 20008")
    void assignPermissionsToNotExistRoleShouldFail() {
        assertThatThrownBy(() -> sysRoleService.assignPermissions(99999999L, List.of(PERM_KB_LIST_ID)))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.ROLE_NOT_FOUND.getCode());
    }
}
