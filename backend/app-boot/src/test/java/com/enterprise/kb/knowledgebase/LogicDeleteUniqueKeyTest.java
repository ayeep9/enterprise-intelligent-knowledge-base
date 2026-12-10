package com.enterprise.kb.knowledgebase;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * P1-④「逻辑删除唯一键冲突」复现与验收测试骨架。
 *
 * <p><b>本类只定义契约，不含任何业务修复代码</b>；修复实现位于
 * {@code KnowledgeBaseService#create}（以及可选的一次性迁移脚本）。</p>
 *
 * <p><b>缺陷现象</b>：删除知识库后无法用同名重建——返回 {@code 10001}
 * 「知识库名称「X」已被占用（含已删除的同名知识库），请换一个名称」。</p>
 *
 * <p><b>根因（已定位）</b></p>
 * <ol>
 *   <li>{@code db/01-schema.sql:154} 的唯一键 {@code uk_kb_owner_name(owner_id, name)} <b>不含删除标记</b>；</li>
 *   <li>{@code KnowledgeBase extends BaseEntity}，{@code deleted} 带 {@code @TableLogic}
 *       （全局 {@code logic-delete-field: deleted}）→ 删除只是 {@code UPDATE deleted=1}，行仍在表中；</li>
 *   <li>因此"删掉再建同名"必然撞唯一键；stage10 只做了错误提示优化（catch
 *       {@code DuplicateKeyException} → 可读 message），功能上依然无法重建。</li>
 * </ol>
 *
 * <p><b>复现步骤</b>（详见 docs/p1/p1-04-kb-logic-del-unique-key.md）</p>
 * <ol>
 *   <li>创建知识库「X」；</li>
 *   <li>{@code DELETE /api/knowledge-bases/{id}} → 成功，列表里消失；</li>
 *   <li>{@code POST /api/knowledge-bases} 创建同名「X」→ <b>当前失败</b>（10001）；</li>
 *   <li>库内确认：{@code SELECT id, name, deleted FROM kb_knowledge_base WHERE name='X'} → 1 行 {@code deleted=1}。</li>
 * </ol>
 *
 * <p><b>当前状态（修复后）</b>：全部用例应为绿。其中 A4/A5 相关是"先行守卫"，
 * 用于防止"为了让重建成功而放宽唯一性"或"复活已删除知识库"两类走偏；
 * A6 断言专用业务码 30013；A7/A8 覆盖并发创建与多轮删除重建。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
@DisplayName("P1-④：逻辑删除唯一键冲突（删除后同名必须可重建）")
@org.junit.jupiter.api.Tag("integration")
class LogicDeleteUniqueKeyTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    // ==================================================================
    // A1 + A2：删除后同名重建必须成功，且是"新库"
    // ==================================================================

    @Test
    @DisplayName("A1+A2：删除后同名重建应成功，且得到不继承旧数据的新知识库")
    void recreateWithSameNameAfterDeleteShouldSucceed() throws Exception {
        String token = login("admin", "123456");
        String name = "P1同名复现-" + System.nanoTime();

        long firstId = createKnowledgeBase(token, name);
        deleteKnowledgeBase(token, firstId);

        // 当前缺陷点：这一步返回 10001（唯一键冲突）
        long secondId = createKnowledgeBase(token, name);

        assertThat(secondId)
                .as("重建必须产生新知识库（不得复活旧行）")
                .isNotEqualTo(firstId);

        JsonNode recreated = findKnowledgeBase(token, secondId);
        assertThat(recreated.isMissingNode())
                .as("重建后的知识库必须出现在列表中（id=%s）", secondId)
                .isFalse();
        assertThat(recreated.path("name").asText()).isEqualTo(name);
        assertThat(recreated.path("docCount").asInt()).as("新库不得继承旧库文档数").isZero();
        assertThat(recreated.path("chunkCount").asInt()).as("新库不得继承旧库切片数").isZero();
    }

    // ==================================================================
    // A3：重建后功能可用（端到端）
    // ==================================================================

    @Test
    @DisplayName("A3：重建后的知识库可正常上传文档（新库确实可用，不是空壳）")
    void recreatedKnowledgeBaseShouldBeUsable() throws Exception {
        String token = login("admin", "123456");
        String name = "P1重建可用-" + System.nanoTime();

        long firstId = createKnowledgeBase(token, name);
        deleteKnowledgeBase(token, firstId);
        long secondId = createKnowledgeBase(token, name);

        mockMvc.perform(multipart("/api/documents/upload/simple")
                        .file(new MockMultipartFile("file", "after-recreate.txt", "text/plain",
                                "重建后上传验证".getBytes(StandardCharsets.UTF_8)))
                        .param("kbId", String.valueOf(secondId))
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        assertThat(findKnowledgeBase(token, secondId).path("docCount").asInt())
                .as("上传后新库文档数应为 1")
                .isEqualTo(1);
    }

    // ==================================================================
    // A5 + A6：先行守卫——唯一性不得被放宽
    // ==================================================================

    @Test
    @DisplayName("守卫：同一 owner 下未删除的同名知识库仍必须被拒绝（唯一性不回归）")
    void duplicateActiveNameShouldStillBeRejected() throws Exception {
        String token = login("admin", "123456");
        String name = "P1唯一性守卫-" + System.nanoTime();

        createKnowledgeBase(token, name);

        String body = mockMvc.perform(post("/api/knowledge-bases")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(kbBody(name)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        int code = objectMapper.readTree(body).path("code").asInt();
        assertThat(code)
                .as("同名存活知识库必须被拒绝，且使用专用业务码，响应=%s", body)
                .isEqualTo(30013);
    }

    // ==================================================================
    // A4：先行守卫——已删除知识库不得复活
    // ==================================================================

    @Test
    @DisplayName("守卫：已删除知识库不得出现在列表中，且针对旧 id 的写操作必须报错")
    void deletedKnowledgeBaseShouldNotReappearInListAndDetail() throws Exception {
        String token = login("admin", "123456");
        String name = "P1不复活守卫-" + System.nanoTime();

        long kbId = createKnowledgeBase(token, name);
        deleteKnowledgeBase(token, kbId);

        String listBody = mockMvc.perform(get("/api/knowledge-bases")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(listBody).as("已删除知识库不得出现在列表中").doesNotContain(name);

        // 注意：本模块没有"知识库详情"接口（GET /api/knowledge-bases/{kbId} 会返回 10004 请求方法不支持），
        // 因此用"重复删除"验证该 id 已被视为不存在：以 30001（知识库不存在）或 30002（无权访问）失败即可，
        // 但绝不允许返回 code=0（那意味着删除没有真正生效）。
        String reDelete = mockMvc.perform(delete("/api/knowledge-bases/" + kbId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        int code = objectMapper.readTree(reDelete).path("code").asInt();
        assertThat(code)
                .as("重复删除已删除的知识库不得成功，响应=%s", reDelete)
                .isIn(30001, 30002);
    }

    // ==================================================================
    // A2 + A4：重建不得继承旧库数据（防止"复活旧行"的偷懒方案）
    // ==================================================================

    @Test
    @DisplayName("守卫：重建后的新库不得继承被删知识库的文档/成员")
    void recreatedKnowledgeBaseMustNotInheritOldDocuments() throws Exception {
        String token = login("admin", "123456");
        String name = "P1不继承守卫-" + System.nanoTime();

        long firstId = createKnowledgeBase(token, name);
        uploadSimple(token, firstId, "old-doc.txt", "旧库文档".getBytes(StandardCharsets.UTF_8));
        deleteKnowledgeBase(token, firstId);

        long secondId = createKnowledgeBase(token, name);

        String docs = mockMvc.perform(get("/api/documents")
                        .param("kbId", String.valueOf(secondId))
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(docs).as("新库不得出现旧库文档").doesNotContain("old-doc.txt");
        assertThat(findKnowledgeBase(token, secondId).path("docCount").asInt()).isZero();
    }

    // ==================================================================
    // 同类风险点核查：成员表不是逻辑删除，重新添加本就正常
    // ==================================================================

    @Test
    @DisplayName("核查：成员移除后重新添加同一主体应成功（KbMember 为物理删除，本缺陷不涉及）")
    void memberReAddAfterRemoveShouldSucceed() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, "P1成员核查-" + System.nanoTime());
        long subjectId = anyOtherUserId(token);

        String addBody = "{\"subjectType\":\"USER\",\"subjectId\":" + subjectId + ",\"perm\":\"READ\"}";
        String added = mockMvc.perform(post("/api/knowledge-bases/" + kbId + "/members")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(addBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long memberId = objectMapper.readTree(added).path("data").path("id").asLong();

        mockMvc.perform(delete("/api/knowledge-bases/" + kbId + "/members/" + memberId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        // 重新添加同一主体：必须成功（唯一键 uk_kb_member_subject 与逻辑删除无关）
        mockMvc.perform(post("/api/knowledge-bases/" + kbId + "/members")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subjectType\":\"USER\",\"subjectId\":" + subjectId + ",\"perm\":\"WRITE\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
    }

    // ==================================================================
    // A7：并发同名重建（修复后启用）
    // ==================================================================

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @DisplayName("A7：并发同名创建/重建只允许一个成功，不出现同名存活脏数据")
    void concurrentRecreateWithSameNameShouldAllowExactlyOne() throws Exception {
        String token = login("admin", "123456");
        String name = "P1并发同名-" + System.nanoTime();
        try {
            // 第一轮：无历史行时并发创建同名
            assertThat(concurrentCreateCount(token, name, 4))
                    .as("并发创建同名：只允许一个成功")
                    .isEqualTo(1);
            assertThat(liveCount(name)).as("存活行必须恰好 1 条").isEqualTo(1);

            // 逻辑删除，制造"已删除历史行"
            deleteKnowledgeBase(token, liveIdOf(name));
            assertThat(liveCount(name)).as("删除后不应有存活行").isZero();
            assertThat(deletedCount(name)).as("应留下 1 条已删除历史行").isEqualTo(1);

            // 第二轮：删除后并发重建同名——这正是修复前必然失败的场景
            assertThat(concurrentCreateCount(token, name, 4))
                    .as("删除后并发重建同名：仍只允许一个成功")
                    .isEqualTo(1);
            assertThat(liveCount(name)).as("存活行仍恰好 1 条").isEqualTo(1);
            assertThat(deletedCount(name)).as("已删除历史行与存活行并存").isEqualTo(1);
        } finally {
            jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE name = ?", name);
        }
    }

    // ==================================================================
    // A8：多轮「创建 → 逻辑删除 → 重建」不得冲突，历史同名行可共存
    // ==================================================================

    @Test
    @DisplayName("A8：多轮删除重建不冲突，且多条已删除同名行可共存、存活行始终唯一")
    void repeatedDeleteAndRecreateShouldKeepExactlyOneLiveRow() throws Exception {
        String token = login("admin", "123456");
        String name = "P1多轮重建-" + System.nanoTime();

        for (int round = 1; round <= 3; round++) {
            long kbId = createKnowledgeBase(token, name);
            assertThat(liveCount(name)).as("第 %s 轮：存活行应恰好 1 条", round).isEqualTo(1);
            deleteKnowledgeBase(token, kbId);
            assertThat(liveCount(name)).as("第 %s 轮删除后：不应有存活行", round).isZero();
            assertThat(deletedCount(name)).as("第 %s 轮删除后：历史行累计 %s 条", round, round).isEqualTo(round);
        }

        // 历史已有 3 条同名已删除记录，仍可再次创建同名
        createKnowledgeBase(token, name);
        assertThat(liveCount(name)).as("存活行仍恰好 1 条").isEqualTo(1);
        assertThat(deletedCount(name)).as("3 条历史行不受影响").isEqualTo(3);
    }

    // ==================================================================
    // 测试辅助
    // ==================================================================

    /**
     * 并发创建同名知识库，返回成功（code=0）的次数。
     *
     * @param token   令牌
     * @param name    知识库名称
     * @param threads 并发线程数
     * @return 成功次数
     * @throws Exception 执行失败
     */
    private int concurrentCreateCount(String token, String name, int threads) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>(threads);
        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    String body = mockMvc.perform(post("/api/knowledge-bases")
                                    .header("Authorization", "Bearer " + token)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(kbBody(name)))
                            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
                    return objectMapper.readTree(body).path("code").asInt();
                }));
            }
            start.countDown();
            int success = 0;
            for (Future<Integer> future : futures) {
                Integer code = future.get(30, TimeUnit.SECONDS);
                if (code != null && code == 0) {
                    success++;
                }
            }
            return success;
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 统计同名"存活"知识库行数（绕过 MyBatis-Plus 的逻辑删除过滤，直接查库）。
     *
     * @param name 名称
     * @return 存活行数
     */
    private int liveCount(String name) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM kb_knowledge_base WHERE name = ? AND deleted = 0", Integer.class, name);
        return count == null ? 0 : count;
    }

    /**
     * 统计同名"已删除"历史行数。
     *
     * @param name 名称
     * @return 已删除行数
     */
    private int deletedCount(String name) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM kb_knowledge_base WHERE name = ? AND deleted = 1", Integer.class, name);
        return count == null ? 0 : count;
    }

    /**
     * 取同名存活知识库的 ID。
     *
     * @param name 名称
     * @return 知识库ID
     */
    private long liveIdOf(String name) {
        Long id = jdbcTemplate.queryForObject(
                "SELECT id FROM kb_knowledge_base WHERE name = ? AND deleted = 0", Long.class, name);
        return id == null ? 0L : id;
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
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String token = objectMapper.readTree(body).path("data").path("token").asText();
        assertThat(token).as("登录未取到令牌，响应=%s", body).isNotBlank();
        return token;
    }

    /**
     * 创建知识库。
     *
     * <p>断言 code=0：本骨架用它来表达 A1（同名重建必须成功）；
     * 修复前该断言会在第二次调用时失败（当前返回 10001），这正是"红"的来源。</p>
     *
     * @param token 令牌
     * @param name  名称
     * @return 知识库ID
     * @throws Exception 请求失败
     */
    private long createKnowledgeBase(String token, String name) throws Exception {
        String body = mockMvc.perform(post("/api/knowledge-bases")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(kbBody(name)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data").path("id").asLong();
    }

    /**
     * 删除知识库（期望成功）。
     *
     * @param token 令牌
     * @param kbId  知识库ID
     * @throws Exception 请求失败
     */
    private void deleteKnowledgeBase(String token, long kbId) throws Exception {
        mockMvc.perform(delete("/api/knowledge-bases/" + kbId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
    }

    /**
     * 在列表里按 ID 查找知识库（本模块没有详情接口，列表是唯一读取入口）。
     *
     * @param token 令牌
     * @param kbId  知识库ID
     * @return 命中的节点；未命中时返回 {@code MissingNode}
     * @throws Exception 请求失败
     */
    private JsonNode findKnowledgeBase(String token, long kbId) throws Exception {
        String body = mockMvc.perform(get("/api/knowledge-bases")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        for (JsonNode node : objectMapper.readTree(body).path("data")) {
            if (node.path("id").asLong() == kbId) {
                return node;
            }
        }
        return com.fasterxml.jackson.databind.node.MissingNode.getInstance();
    }

    /**
     * 直传文档。
     *
     * @param token 令牌
     * @param kbId  知识库ID
     * @param name  文件名
     * @param bytes 内容
     * @throws Exception 请求失败
     */
    private void uploadSimple(String token, long kbId, String name, byte[] bytes) throws Exception {
        mockMvc.perform(multipart("/api/documents/upload/simple")
                        .file(new MockMultipartFile("file", name, "text/plain", bytes))
                        .param("kbId", String.valueOf(kbId))
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
    }

    /**
     * 构造创建知识库的请求体。
     *
     * @param name 名称
     * @return JSON
     */
    private String kbBody(String name) {
        return "{\"name\":\"" + name + "\",\"description\":\"P1骨架\",\"visibility\":0}";
    }

    /**
     * 取一个"不是当前登录用户"的真实用户ID，用作成员主体。
     *
     * <p>避免硬编码主体ID：成员接口会校验主体是否存在，用列表里的真实用户最稳。</p>
     *
     * @param token 令牌
     * @return 用户ID
     * @throws Exception 请求失败
     */
    private long anyOtherUserId(String token) throws Exception {
        String meBody = mockMvc.perform(get("/api/auth/me")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long currentUserId = objectMapper.readTree(meBody).path("data").path("id").asLong();

        String listBody = mockMvc.perform(get("/api/system/users").param("size", "20")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        for (JsonNode record : objectMapper.readTree(listBody).path("data").path("records")) {
            long id = record.path("id").asLong();
            if (id != currentUserId && id > 0) {
                return id;
            }
        }
        throw new IllegalStateException("未找到可用的成员主体用户，响应=" + listBody);
    }
}
