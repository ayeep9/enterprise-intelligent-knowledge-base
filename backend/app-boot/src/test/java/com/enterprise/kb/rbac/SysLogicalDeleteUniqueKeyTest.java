package com.enterprise.kb.rbac;

import com.enterprise.kb.rbac.entity.SysPermission;
import com.enterprise.kb.rbac.entity.SysRole;
import com.enterprise.kb.rbac.mapper.SysPermissionMapper;
import com.enterprise.kb.rbac.mapper.SysRoleMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * sys_user / sys_role / sys_permission 逻辑删除唯一键冲突修复的验收测试。
 *
 * <p><b>缺陷</b>：三张表都是逻辑删除（deleted=1 的行仍在表内），而唯一索引直接绑定
 * 登录名/角色编码/权限编码，看不到 deleted → 已删除的残留行仍占用名称位，
 * 「删除后再建同名/同编码」必然撞 1062；并发创建时应用层"先查再插"也拦不住。</p>
 *
 * <p><b>修复</b>：为三张表新增存活行生成列（已删除为 NULL），唯一索引改建在存活列上：
 * 存活行仍然唯一，而同名/同编码的历史行可以无限保留（MySQL 唯一索引不约束 NULL）。
 * 详见 {@code db/06-unique-key-logical-delete-sys.sql} 与
 * {@code docs/p1/p1-05-sys-logic-del-unique-key.md}。</p>
 *
 * <p><b>覆盖</b>：删除后重建同名成功、同名存活仍被拒（专用码 20006）、
 * 多线程并发创建恰好一个成功、多轮删除重建的历史行共存；
 * 角色/权限没有写入接口（由初始化脚本落库），因此用 Mapper 级别用例覆盖其唯一约束语义。</p>
 *
 * <p><b>事务说明</b>：并发用例必须让数据真正提交（多线程才能互相看见），
 * 因此本类不使用测试事务，改为用唯一后缀命名 + 结束时物理清理。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest
@AutoConfigureMockMvc
@DisplayName("P1-⑤：sys_* 逻辑删除唯一键冲突（存活行唯一）")
@org.junit.jupiter.api.Tag("integration")
class SysLogicalDeleteUniqueKeyTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private SysRoleMapper sysRoleMapper;

    @Autowired
    private SysPermissionMapper sysPermissionMapper;

    // ==================================================================
    // sys_user：API 链路
    // ==================================================================

    @Test
    @DisplayName("A1：删除用户后再次创建同名用户应成功（无唯一键报错）")
    void recreateUserWithSameUsernameAfterDeleteShouldSucceed() throws Exception {
        String token = login("admin", "123456");
        String username = "recon_user_" + System.nanoTime();
        try {
            CreateResult first = createUser(token, username);
            assertThat(first.code).as("首次创建应成功").isZero();
            assertThat(deleteUser(token, first.id)).as("逻辑删除应成功").isZero();

            CreateResult second = createUser(token, username);
            assertThat(second.code).as("删除后重建同名用户应成功").isZero();
            assertThat(second.id).as("应是新用户，不复用旧行").isNotEqualTo(first.id);
            assertThat(liveUserCount(username)).as("同名存活用户恰好 1 条").isEqualTo(1);
            assertThat(deletedUserCount(username)).as("保留 1 条已删除历史行").isEqualTo(1);
        } finally {
            purgeUser(username);
        }
    }

    @Test
    @DisplayName("A2：存在启用同名用户时再创建应被拒，且返回专用码 20006")
    void duplicateActiveUsernameShouldBeRejectedWithDedicatedCode() throws Exception {
        String token = login("admin", "123456");
        String username = "recon_dup_" + System.nanoTime();
        try {
            assertThat(createUser(token, username).code).isZero();

            String body = mockMvc.perform(post("/api/system/users")
                            .header("Authorization", "Bearer " + token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"username\":\"" + username + "\",\"password\":\"123456\"}"))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

            assertThat(objectMapper.readTree(body).path("code").asInt())
                    .as("同名存活必须被拒且使用专用业务码，响应=%s", body)
                    .isEqualTo(20006);
        } finally {
            purgeUser(username);
        }
    }

    @Test
    @DisplayName("A3：多线程并发创建同名用户恰好一个成功，其余 20006，无脏数据")
    void concurrentCreateSameUsernameShouldAllowExactlyOne() throws Exception {
        String token = login("admin", "123456");
        String username = "recon_conc_" + System.nanoTime();
        try {
            List<Integer> codes = concurrentCreateUsers(token, username, 4);
            long success = codes.stream().filter(code -> code == 0).count();
            long conflict = codes.stream().filter(code -> code == 20006).count();

            assertThat(success).as("并发创建只允许一个成功，codes=%s", codes).isEqualTo(1);
            assertThat(conflict).as("其余请求应返回 20006，codes=%s", codes).isEqualTo(3);
            assertThat(liveUserCount(username)).as("同名存活用户恰好 1 条（无脏数据）").isEqualTo(1);
        } finally {
            purgeUser(username);
        }
    }

    @Test
    @DisplayName("A4：多轮「创建 → 逻辑删除」后历史行共存，且仍可再次创建同名")
    void repeatedDeleteAndRecreateShouldKeepHistoryRows() throws Exception {
        String token = login("admin", "123456");
        String username = "recon_multi_" + System.nanoTime();
        try {
            for (int round = 1; round <= 3; round++) {
                CreateResult created = createUser(token, username);
                assertThat(created.code).as("第 %s 轮创建应成功", round).isZero();
                assertThat(liveUserCount(username)).as("第 %s 轮：存活应恰好 1 条", round).isEqualTo(1);
                assertThat(deleteUser(token, created.id)).as("第 %s 轮删除应成功", round).isZero();
                assertThat(liveUserCount(username)).as("第 %s 轮删除后无存活", round).isZero();
                assertThat(deletedUserCount(username)).as("历史行累计 %s 条", round).isEqualTo(round);
            }

            assertThat(createUser(token, username).code).as("3 条历史行共存时仍可重建同名").isZero();
            assertThat(liveUserCount(username)).isEqualTo(1);
            assertThat(deletedUserCount(username)).isEqualTo(3);
        } finally {
            purgeUser(username);
        }
    }

    // ==================================================================
    // sys_role / sys_permission：Mapper 链路（这两张表没有写入接口，由初始化脚本落库）
    // ==================================================================

    @Test
    @DisplayName("B1：角色编码删除后可重建，且存活编码仍唯一（并发恰好一个成功）")
    void roleCodeShouldBeReusableAfterDeleteAndUniqueWhileAlive() throws Exception {
        String reusedCode = "RECON_ROLE_" + System.nanoTime();
        // 并发用例必须用"全新编码"，否则所有线程都会撞已存在的存活行（那是另一条断言）
        String concurrentCode = reusedCode + "_C";
        try {
            long firstId = insertRole(reusedCode);
            sysRoleMapper.deleteById(firstId); // 逻辑删除
            assertThat(liveRoleCount(reusedCode)).as("删除后无存活角色").isZero();

            long secondId = insertRole(reusedCode);
            assertThat(secondId).as("删除后可用同编码重建").isPositive();
            assertThat(liveRoleCount(reusedCode)).isEqualTo(1);
            assertThat(deletedRoleCount(reusedCode)).isEqualTo(1);

            // 并发插入同一个"全新编码"：数据库唯一索引兜底，恰好一个成功
            List<Boolean> results = concurrentInsertRoles(concurrentCode, 4);
            assertThat(results.stream().filter(Boolean::booleanValue).count())
                    .as("并发插入同编码只允许一个成功，results=%s", results)
                    .isEqualTo(1);
            assertThat(liveRoleCount(concurrentCode)).as("存活编码唯一").isEqualTo(1);
        } finally {
            jdbcTemplate.update("DELETE FROM sys_role WHERE role_code IN (?, ?)", reusedCode, concurrentCode);
        }
    }

    @Test
    @DisplayName("B2：权限编码删除后可重建，且存活编码仍唯一（并发恰好一个成功）")
    void permissionCodeShouldBeReusableAfterDeleteAndUniqueWhileAlive() throws Exception {
        String reusedCode = "recon:perm:" + System.nanoTime();
        String concurrentCode = reusedCode + ":c";
        try {
            long firstId = insertPermission(reusedCode);
            sysPermissionMapper.deleteById(firstId);
            assertThat(livePermissionCount(reusedCode)).as("删除后无存活权限").isZero();

            long secondId = insertPermission(reusedCode);
            assertThat(secondId).as("删除后可用同编码重建").isPositive();
            assertThat(livePermissionCount(reusedCode)).isEqualTo(1);
            assertThat(deletedPermissionCount(reusedCode)).isEqualTo(1);

            List<Boolean> results = concurrentInsertPermissions(concurrentCode, 4);
            assertThat(results.stream().filter(Boolean::booleanValue).count())
                    .as("并发插入同编码只允许一个成功，results=%s", results)
                    .isEqualTo(1);
            assertThat(livePermissionCount(concurrentCode)).as("存活编码唯一").isEqualTo(1);
        } finally {
            jdbcTemplate.update("DELETE FROM sys_permission WHERE perm_code IN (?, ?)", reusedCode, concurrentCode);
        }
    }

    // ==================================================================
    // 测试辅助
    // ==================================================================

    /** 创建用户的结果（code + 用户ID） */
    private record CreateResult(int code, long id) {
    }

    /**
     * 通过接口创建用户。
     *
     * @param token    令牌
     * @param username 登录名
     * @return 结果（code 与 用户ID；失败时 id=0）
     * @throws Exception 请求失败
     */
    private CreateResult createUser(String token, String username) throws Exception {
        String body = mockMvc.perform(post("/api/system/users")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"123456\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        int code = objectMapper.readTree(body).path("code").asInt();
        String idText = objectMapper.readTree(body).path("data").asText("");
        return new CreateResult(code, code == 0 && !idText.isBlank() ? Long.parseLong(idText) : 0L);
    }

    /**
     * 通过接口删除用户（逻辑删除）。
     *
     * @param token  令牌
     * @param userId 用户ID
     * @return 业务码
     * @throws Exception 请求失败
     */
    private int deleteUser(String token, long userId) throws Exception {
        String body = mockMvc.perform(delete("/api/system/users/" + userId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("code").asInt();
    }

    /**
     * 并发创建同名用户，返回每个请求的业务码。
     *
     * @param token    令牌
     * @param username 登录名
     * @param threads  线程数
     * @return 业务码列表
     * @throws Exception 执行失败
     */
    private List<Integer> concurrentCreateUsers(String token, String username, int threads) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>(threads);
        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return createUser(token, username).code();
                }));
            }
            start.countDown();
            List<Integer> codes = new ArrayList<>(threads);
            for (Future<Integer> future : futures) {
                codes.add(future.get(30, TimeUnit.SECONDS));
            }
            return codes;
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 插入角色（Mapper 链路，角色表没有写入接口）。
     *
     * @param roleCode 角色编码
     * @return 角色ID
     */
    private long insertRole(String roleCode) {
        SysRole role = new SysRole();
        role.setRoleCode(roleCode);
        role.setRoleName("recon-role");
        role.setSort(0);
        role.setStatus(1);
        sysRoleMapper.insert(role);
        return role.getId();
    }

    /**
     * 插入权限（Mapper 链路）。
     *
     * @param permCode 权限编码
     * @return 权限ID
     */
    private long insertPermission(String permCode) {
        SysPermission permission = new SysPermission();
        permission.setPermCode(permCode);
        permission.setPermName("recon-perm");
        permission.setType("API");
        permission.setParentId(0L);
        permission.setSort(0);
        permission.setStatus(1);
        sysPermissionMapper.insert(permission);
        return permission.getId();
    }

    /**
     * 并发插入同编码角色（唯一索引兜底）。
     *
     * @param roleCode 角色编码
     * @param threads  线程数
     * @return 每个线程是否成功
     * @throws Exception 执行失败
     */
    private List<Boolean> concurrentInsertRoles(String roleCode, int threads) throws Exception {
        return concurrentInsert(threads, () -> insertRole(roleCode));
    }

    /**
     * 并发插入同编码权限（唯一索引兜底）。
     *
     * @param permCode 权限编码
     * @param threads  线程数
     * @return 每个线程是否成功
     * @throws Exception 执行失败
     */
    private List<Boolean> concurrentInsertPermissions(String permCode, int threads) throws Exception {
        return concurrentInsert(threads, () -> insertPermission(permCode));
    }

    /**
     * 并发执行插入，成功返回 true、唯一键冲突返回 false（其它异常照常抛出）。
     *
     * @param threads 线程数
     * @param insert  插入动作
     * @return 每个线程的结果
     * @throws Exception 执行失败
     */
    private List<Boolean> concurrentInsert(int threads, java.util.concurrent.Callable<Long> insert) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> futures = new ArrayList<>(threads);
        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    try {
                        insert.call();
                        return true;
                    } catch (org.springframework.dao.DuplicateKeyException ex) {
                        return false;
                    }
                }));
            }
            start.countDown();
            List<Boolean> results = new ArrayList<>(threads);
            for (Future<Boolean> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 物理清理测试用户（测试数据不入库残留）。
     *
     * @param username 登录名
     */
    private void purgeUser(String username) {
        jdbcTemplate.update("DELETE FROM sys_user_role WHERE user_id IN (SELECT id FROM sys_user WHERE username = ?)", username);
        jdbcTemplate.update("DELETE FROM sys_user WHERE username = ?", username);
    }

    /**
     * 登录并取令牌。
     *
     * @param username 登录名
     * @param password 密码
     * @return JWT 令牌
     * @throws Exception 请求失败
     */
    private String login(String username, String password) throws Exception {
        String body = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data").path("token").asText();
    }

    private int liveUserCount(String username) {
        return count("SELECT COUNT(1) FROM sys_user WHERE username = ? AND deleted = 0", username);
    }

    private int deletedUserCount(String username) {
        return count("SELECT COUNT(1) FROM sys_user WHERE username = ? AND deleted = 1", username);
    }

    private int liveRoleCount(String roleCode) {
        return count("SELECT COUNT(1) FROM sys_role WHERE role_code = ? AND deleted = 0", roleCode);
    }

    private int deletedRoleCount(String roleCode) {
        return count("SELECT COUNT(1) FROM sys_role WHERE role_code = ? AND deleted = 1", roleCode);
    }

    private int livePermissionCount(String permCode) {
        return count("SELECT COUNT(1) FROM sys_permission WHERE perm_code = ? AND deleted = 0", permCode);
    }

    private int deletedPermissionCount(String permCode) {
        return count("SELECT COUNT(1) FROM sys_permission WHERE perm_code = ? AND deleted = 1", permCode);
    }

    /**
     * 统计计数（直接查库，绕过 MyBatis-Plus 的逻辑删除过滤）。
     *
     * @param sql  统计 SQL
     * @param args 参数
     * @return 计数
     */
    private int count(String sql, Object... args) {
        Integer value = jdbcTemplate.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }
}
