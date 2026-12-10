package com.enterprise.kb.rbac.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.rbac.dto.UserCreateRequest;
import com.enterprise.kb.rbac.dto.UserResponse;
import com.enterprise.kb.rbac.entity.SysRole;
import com.enterprise.kb.rbac.entity.SysUser;
import com.enterprise.kb.rbac.entity.SysUserRole;
import com.enterprise.kb.rbac.mapper.SysRoleMapper;
import com.enterprise.kb.rbac.mapper.SysUserMapper;
import com.enterprise.kb.rbac.mapper.SysUserRoleMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 用户管理服务。
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SysUserService extends ServiceImpl<SysUserMapper, SysUser> {

    /**
     * 逻辑删除标记值，与 {@code mybatis-plus.global-config.db-config.logic-delete-value} 保持一致。
     *
     * <p>删除时用一条显式 UPDATE 同时写入 {@code deleted} 与 {@code delete_time}，
     * 保证"删除标记"与"删除时间"不会出现半个状态。</p>
     */
    private static final int LOGIC_DELETED = 1;

    private final SysUserRoleMapper sysUserRoleMapper;
    private final SysRoleMapper sysRoleMapper;
    private final PasswordEncoder passwordEncoder;

    /**
     * 分页查询用户。
     *
     * <p>角色信息采用「一次批量查询 + 内存分组」而非逐个用户查询，
     * 避免一页 20 条产生 20 次额外 SQL（N+1 问题）。</p>
     *
     * @param current 页码，从 1 开始
     * @param size    每页条数
     * @param keyword 模糊匹配登录名或昵称，可为空
     * @return 分页结果
     */
    public PageResult<UserResponse> pageUsers(long current, long size, String keyword) {
        LambdaQueryWrapper<SysUser> wrapper = Wrappers.<SysUser>lambdaQuery()
                .and(StringUtils.hasText(keyword), condition -> condition
                        .like(SysUser::getUsername, keyword)
                        .or()
                        .like(SysUser::getNickname, keyword))
                .orderByDesc(SysUser::getCreateTime);
        Page<SysUser> page = page(new Page<>(current, size), wrapper);
        return new PageResult<>(toResponses(page.getRecords()), page.getTotal(), page.getCurrent(), page.getSize());
    }

    /**
     * 新增用户。
     *
     * @param request 新增请求
     * @return 新用户ID
     */
    @Transactional(rollbackFor = Exception.class)
    public Long createUser(UserCreateRequest request) {
        Long exists = baseMapper.selectCount(Wrappers.<SysUser>lambdaQuery()
                .eq(SysUser::getUsername, request.getUsername()));
        if (exists != null && exists > 0) {
            throw new BusinessException(ResultCode.USERNAME_EXISTS);
        }

        SysUser user = new SysUser();
        user.setUsername(request.getUsername());
        user.setPassword(passwordEncoder.encode(request.getPassword()));
        user.setNickname(StringUtils.hasText(request.getNickname()) ? request.getNickname() : request.getUsername());
        user.setEmail(request.getEmail());
        user.setPhone(request.getPhone());
        user.setRemark(request.getRemark());
        user.setStatus(1);
        try {
            save(user);
        } catch (DuplicateKeyException ex) {
            // 唯一索引 uk_sys_user_alive_username 只约束"存活行"：走到这里说明
            // 并发创建时另一个请求刚好抢先落库（已删除的同名历史用户不再占用登录名）
            log.warn("新增用户登录名冲突（已存在启用的同名用户） | username={}", request.getUsername());
            throw new BusinessException(ResultCode.USERNAME_EXISTS,
                    "当前存在启用的同名用户「" + request.getUsername() + "」，请改用其他用户名");
        }

        replaceUserRoles(user.getId(), request.getRoleIds());
        log.info("新增用户 | userId={} | username={}", user.getId(), user.getUsername());
        return user.getId();
    }

    /**
     * 修改用户状态。
     *
     * @param userId 用户ID
     * @param status 目标状态：1=启用，0=停用
     */
    public void updateStatus(Long userId, Integer status) {
        assertNotCurrentUser(userId, "修改状态");
        requireUser(userId);

        SysUser update = new SysUser();
        update.setId(userId);
        update.setStatus(status);
        updateById(update);
        log.info("修改用户状态 | userId={} | status={}", userId, status);
    }

    /**
     * 删除用户（逻辑删除）。
     *
     * <p>同时清理用户-角色关联：关联表无逻辑删除语义，
     * 保留脏关联会让"已删除用户"的角色在统计口径里继续存在。</p>
     *
     * @param userId 用户ID
     */
    @Transactional(rollbackFor = Exception.class)
    public void deleteUser(Long userId) {
        assertNotCurrentUser(userId, "删除");
        requireUser(userId);

        // 逻辑删除用户：一条 UPDATE 同时写入删除标记与删除时间。
        // 生成列 alive_username 随之变为 NULL → 唯一索引不再占用该登录名，
        // 因此"删除用户后重建同名"不会再撞唯一键；而"存活用户登录名唯一"的约束仍然成立。
        update(Wrappers.<SysUser>lambdaUpdate()
                .eq(SysUser::getId, userId)
                .set(SysUser::getDeleted, LOGIC_DELETED)
                .set(SysUser::getDeleteTime, LocalDateTime.now()));
        sysUserRoleMapper.delete(Wrappers.<SysUserRole>lambdaQuery().eq(SysUserRole::getUserId, userId));
        log.info("删除用户 | userId={}", userId);
    }

    /**
     * 给用户分配角色（全量覆盖）。
     *
     * @param userId  用户ID
     * @param roleIds 角色ID列表，空列表表示清空
     */
    @Transactional(rollbackFor = Exception.class)
    public void assignRoles(Long userId, List<Long> roleIds) {
        requireUser(userId);
        replaceUserRoles(userId, roleIds);
        log.info("分配角色 | userId={} | roleIds={}", userId, roleIds);
    }

    /**
     * 查询指定用户已分配的角色编码。
     *
     * @param userId 用户ID
     * @return 角色编码列表
     */
    public List<String> listRoleCodes(Long userId) {
        return baseMapper.selectRoleCodesByUserId(userId);
    }

    /**
     * 全量替换用户的角色关联。
     *
     * @param userId  用户ID
     * @param roleIds 角色ID列表，可为空
     */
    private void replaceUserRoles(Long userId, List<Long> roleIds) {
        List<Long> distinctIds = roleIds == null
                ? List.of()
                : roleIds.stream().filter(Objects::nonNull).distinct().toList();

        // 先校验后删除：参数非法时直接失败，用户原有角色不受影响（不依赖事务回滚兜底）
        if (!distinctIds.isEmpty()) {
            Long count = sysRoleMapper.selectCount(Wrappers.<SysRole>lambdaQuery().in(SysRole::getId, distinctIds));
            if (count == null || count != distinctIds.size()) {
                throw new BusinessException(ResultCode.ROLE_NOT_FOUND);
            }
        }

        sysUserRoleMapper.delete(Wrappers.<SysUserRole>lambdaQuery().eq(SysUserRole::getUserId, userId));
        if (distinctIds.isEmpty()) {
            return;
        }

        for (Long roleId : distinctIds) {
            SysUserRole relation = new SysUserRole();
            relation.setUserId(userId);
            relation.setRoleId(roleId);
            sysUserRoleMapper.insert(relation);
        }
    }

    /**
     * 校验用户存在。
     *
     * @param userId 用户ID
     */
    private void requireUser(Long userId) {
        if (getById(userId) == null) {
            throw new BusinessException(ResultCode.USER_NOT_FOUND);
        }
    }

    /**
     * 禁止对当前登录账号执行敏感操作，避免管理员把自己锁在系统外。
     *
     * @param userId 目标用户ID
     * @param action 操作名称，用于提示文案
     */
    private void assertNotCurrentUser(Long userId, String action) {
        Long currentUserId = SecurityUtils.getCurrentUserIdOrNull();
        if (currentUserId != null && currentUserId.equals(userId)) {
            throw new BusinessException(ResultCode.OPERATE_SELF_FORBIDDEN, "不能" + action + "当前登录账号");
        }
    }

    /**
     * 批量转换用户实体为响应对象（含角色信息）。
     *
     * @param users 用户实体列表
     * @return 响应对象列表
     */
    private List<UserResponse> toResponses(List<SysUser> users) {
        if (users == null || users.isEmpty()) {
            return List.of();
        }
        List<Long> userIds = users.stream().map(SysUser::getId).toList();
        List<SysUserRole> relations = sysUserRoleMapper.selectList(
                Wrappers.<SysUserRole>lambdaQuery().in(SysUserRole::getUserId, userIds));
        Map<Long, List<Long>> roleIdMap = relations.stream().collect(Collectors.groupingBy(
                SysUserRole::getUserId,
                Collectors.mapping(SysUserRole::getRoleId, Collectors.toList())));
        Map<Long, String> roleNameMap = sysRoleMapper
                .selectList(Wrappers.<SysRole>lambdaQuery())
                .stream()
                .collect(Collectors.toMap(SysRole::getId, SysRole::getRoleName, (a, b) -> a));

        return users.stream().map(user -> {
            List<Long> roleIds = roleIdMap.getOrDefault(user.getId(), List.of());
            List<String> roleNames = roleIds.stream()
                    .map(roleNameMap::get)
                    .filter(Objects::nonNull)
                    .toList();
            return UserResponse.of(user, roleIds, roleNames);
        }).toList();
    }
}
