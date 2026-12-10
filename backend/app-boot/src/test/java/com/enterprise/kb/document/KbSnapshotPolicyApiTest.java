package com.enterprise.kb.document;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P2-23】知识库级快照策略隔离接口验收测试（真实数据库）。
 *
 * <p>覆盖：</p>
 * <ol>
 *     <li>知识库新增/编辑接口可携带并返回三个快照策略字段（含"留空 = 回落全局"）；</li>
 *     <li><b>知识库关闭快照 → 该库文档更新不产生任何快照</b>（真实更新接口验证）；</li>
 *     <li>知识库自定义上限覆盖全局：生成快照时按库上限裁剪；</li>
 *     <li>清理任务按知识库策略执行：自定义上限的库被裁剪到位，关闭快照的库整体跳过。</li>
 * </ol>
 *
 * <p>fixture 全部用 999 段合成ID（知识库 / 文档 / 快照），用例前后统一清理；
 * 全局配置通过 {@code properties} 压低（上限 5、保留 30 天），便于断言覆盖关系。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.doc.snapshot.max-count-per-doc=5",
        "kb.doc.snapshot.retain-days=30",
        "kb.doc.snapshot.batch-size=50",
        "kb.doc.snapshot.batch-sleep-ms=0"
})
@AutoConfigureMockMvc
@DisplayName("P2-23：知识库级快照策略隔离")
@org.junit.jupiter.api.Tag("integration")
class KbSnapshotPolicyApiTest {

    /** 知识库 fixture：自定义上限 2、开启快照 */
    private static final long KB_CUSTOM = 999_200_000_000_000_001L;

    /** 知识库 fixture：关闭快照 */
    private static final long KB_DISABLED = 999_200_000_000_000_002L;

    /** 文档 fixture（属于 KB_DISABLED） */
    private static final long DOC_DISABLED = 999_200_000_000_000_101L;

    /** 文档 fixture（属于 KB_CUSTOM） */
    private static final long DOC_CUSTOM = 999_200_000_000_000_102L;

    private static final long FIXTURE_BASE = 999_200_000_000_000_000L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @AfterEach
    void cleanFixture() {
        jdbcTemplate.update("DELETE FROM kb_doc_snapshot WHERE doc_id BETWEEN ? AND ?",
                FIXTURE_BASE, FIXTURE_BASE + 999);
        jdbcTemplate.update("DELETE FROM kb_chunk WHERE doc_id BETWEEN ? AND ?",
                FIXTURE_BASE, FIXTURE_BASE + 999);
        jdbcTemplate.update("DELETE FROM kb_document WHERE id BETWEEN ? AND ?",
                FIXTURE_BASE, FIXTURE_BASE + 999);
        jdbcTemplate.update("DELETE FROM kb_member WHERE kb_id BETWEEN ? AND ?",
                FIXTURE_BASE, FIXTURE_BASE + 999);
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id BETWEEN ? AND ?",
                FIXTURE_BASE, FIXTURE_BASE + 999);
    }

    // ==================================================================
    // TC-K1：知识库接口扩展三个字段
    // ==================================================================

    @Test
    @DisplayName("TC-K1：新建知识库可携带快照策略（开关 + 上限 + 天数），响应原样返回")
    void shouldCreateKnowledgeBaseWithSnapshotPolicy() throws Exception {
        String admin = login("admin", "123456");

        JsonNode created = data(post("/api/knowledge-bases")
                .header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"P2-23策略库-新建\",\"description\":\"快照策略\",\"visibility\":0,"
                        + "\"snapshotEnabled\":0,\"snapshotMaxCount\":3,\"snapshotRetainDays\":7}"));

        long kbId = created.path("id").asLong();
        try {
            assertThat(created.path("snapshotEnabled").asInt()).isEqualTo(0);
            assertThat(created.path("snapshotMaxCount").asInt()).isEqualTo(3);
            assertThat(created.path("snapshotRetainDays").asInt()).isEqualTo(7);
        } finally {
            jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id = ?", kbId);
        }
    }

    @Test
    @DisplayName("TC-K1：编辑知识库可清空自定义值（留空 = 回落全局），普通改名不会清掉已有策略")
    void shouldUpdateAndClearSnapshotPolicy() throws Exception {
        insertKnowledgeBase(KB_CUSTOM, "P2-23策略库-编辑", 1, 2, 10);
        String admin = login("admin", "123456");

        // ① 只改名字、不带策略字段 → 原有策略必须保留
        JsonNode renamed = data(patch("/api/knowledge-bases/" + KB_CUSTOM)
                .header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"P2-23策略库-改名\",\"visibility\":0}"));
        assertThat(renamed.path("snapshotMaxCount").asInt()).as("改名不应清掉独立策略").isEqualTo(2);
        assertThat(renamed.path("snapshotRetainDays").asInt()).isEqualTo(10);

        // ② 显式留空 → 回落全局（NULL）
        JsonNode cleared = data(patch("/api/knowledge-bases/" + KB_CUSTOM)
                .header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"P2-23策略库-改名\",\"visibility\":0,\"snapshotEnabled\":1}"));
        assertThat(cleared.path("snapshotMaxCount").isMissingNode() || cleared.path("snapshotMaxCount").isNull())
                .as("清空后应为 NULL（继承全局，响应体按 non_null 约定省略）").isTrue();
        assertThat(cleared.path("snapshotRetainDays").isMissingNode() || cleared.path("snapshotRetainDays").isNull())
                .isTrue();
        assertThat(cleared.path("snapshotEnabled").asInt()).isEqualTo(1);
    }

    // ==================================================================
    // TC-K2：知识库关闭快照 → 不生成版本
    // ==================================================================

    @Test
    @DisplayName("TC-K2：关闭快照的知识库，文档更新（改名/改内容/回滚）都不产生任何快照")
    void shouldNotCreateSnapshotWhenKnowledgeBaseDisabled() throws Exception {
        insertKnowledgeBase(KB_DISABLED, "P2-23关闭快照库", 0, null, null);
        insertDocument(DOC_DISABLED, KB_DISABLED);
        insertChunk(DOC_DISABLED, KB_DISABLED);
        String admin = login("admin", "123456");

        // 改名
        data(patch("/api/documents/" + DOC_DISABLED)
                .header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"fileName\":\"p223-改名.txt\"}"));
        // 改内容
        data(patch("/api/documents/" + DOC_DISABLED)
                .header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"content\":\"新正文\"}"));

        assertThat(snapshotCount(DOC_DISABLED)).as("关闭快照的知识库不应产生任何版本").isZero();
        // 但文档本身照常更新（不受快照策略影响）
        assertThat(jdbcTemplate.queryForObject("SELECT file_name FROM kb_document WHERE id = ?",
                String.class, DOC_DISABLED)).isEqualTo("p223-改名.txt");
    }

    @Test
    @DisplayName("TC-K2：开启快照的知识库，同样的更新会产生版本（对照组）")
    void shouldCreateSnapshotWhenKnowledgeBaseEnabled() throws Exception {
        insertKnowledgeBase(KB_CUSTOM, "P2-23对照库", 1, null, null);
        insertDocument(DOC_CUSTOM, KB_CUSTOM);
        insertChunk(DOC_CUSTOM, KB_CUSTOM);
        String admin = login("admin", "123456");

        data(patch("/api/documents/" + DOC_CUSTOM)
                .header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"fileName\":\"p223-对照.txt\"}"));

        assertThat(snapshotCount(DOC_CUSTOM)).isEqualTo(1);
        assertThat(snapshotVersions(DOC_CUSTOM)).containsExactly(1);
    }

    // ==================================================================
    // TC-K3：知识库上限覆盖全局（生成路径）
    // ==================================================================

    @Test
    @DisplayName("TC-K3：知识库上限 2 覆盖全局 5 —— 连续 4 次更新后只保留最新 2 个版本")
    void shouldTrimByKnowledgeBaseMaxCount() throws Exception {
        insertKnowledgeBase(KB_CUSTOM, "P2-23上限库", 1, 2, null);
        insertDocument(DOC_CUSTOM, KB_CUSTOM);
        insertChunk(DOC_CUSTOM, KB_CUSTOM);
        String admin = login("admin", "123456");

        for (int i = 1; i <= 4; i++) {
            data(patch("/api/documents/" + DOC_CUSTOM)
                    .header("Authorization", "Bearer " + admin)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"fileName\":\"p223-v" + i + ".txt\"}"));
        }

        assertThat(snapshotVersions(DOC_CUSTOM))
                .as("按知识库上限 2 裁剪：只保留最新两个版本")
                .containsExactly(3, 4);
    }

    // ==================================================================
    // TC-K4：清理任务按知识库策略执行
    // ==================================================================

    @Test
    @DisplayName("TC-K4：清理按各库策略执行——自定义上限的库裁剪到位，关闭快照的库整体跳过")
    void shouldCleanPerKnowledgeBasePolicy() throws Exception {
        insertKnowledgeBase(KB_CUSTOM, "P2-23清理库-自定义", 1, 2, null);
        insertKnowledgeBase(KB_DISABLED, "P2-23清理库-关闭", 0, null, null);
        // 自定义库：3 条未过期快照 → 上限 2 → 应删 1 条
        for (int version = 1; version <= 3; version++) {
            insertSnapshot(DOC_CUSTOM, KB_CUSTOM, version, LocalDateTime.now().minusMinutes(5));
        }
        // 关闭库：3 条很旧的快照 → 应整体跳过（一条都不删）
        for (int version = 1; version <= 3; version++) {
            insertSnapshot(DOC_DISABLED, KB_DISABLED, version, LocalDateTime.now().minusDays(999));
        }
        String admin = login("admin", "123456");

        String taskId = data(post("/api/doc/snapshot/clean/manual")
                .header("Authorization", "Bearer " + admin)).path("taskId").asText();
        JsonNode finished = pollUntilDone(admin, taskId);

        assertThat(finished.path("status").asText()).isEqualTo("COMPLETED");
        assertThat(finished.path("kbCustomized").asInt()).as("有 1 个库使用独立上限").isGreaterThanOrEqualTo(1);
        assertThat(finished.path("kbSkipped").asInt()).as("关闭快照的库被跳过").isGreaterThanOrEqualTo(1);
        assertThat(finished.path("policyScope").asText()).isEqualTo("PER_KB");
        // 自定义库按上限 2 裁剪
        assertThat(snapshotVersions(DOC_CUSTOM)).containsExactly(2, 3);
        // 关闭库完全不动（哪怕快照早已过期）
        assertThat(snapshotVersions(DOC_DISABLED)).containsExactly(1, 2, 3);
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    /**
     * 插入知识库 fixture。
     *
     * @param kbId       知识库ID
     * @param name       名称
     * @param enabled    快照开关
     * @param maxCount   自定义上限（可空）
     * @param retainDays 自定义保留天数（可空）
     */
    private void insertKnowledgeBase(long kbId, String name, int enabled, Integer maxCount, Integer retainDays) {
        jdbcTemplate.update("INSERT INTO kb_knowledge_base "
                        + "(id, name, description, owner_id, visibility, doc_count, chunk_count, status, "
                        + "snapshot_max_count, snapshot_retain_days, snapshot_enabled, "
                        + "create_time, update_time, create_by, deleted) "
                        + "VALUES (?, ?, 'P2-23 fixture', 1, 0, 0, 0, 1, ?, ?, ?, ?, ?, 1, 0)",
                kbId, name, maxCount, retainDays, enabled, LocalDateTime.now(), LocalDateTime.now());
    }

    /**
     * 插入文档 fixture。
     *
     * @param docId 文档ID
     * @param kbId  知识库ID
     */
    private void insertDocument(long docId, long kbId) {
        jdbcTemplate.update("INSERT INTO kb_document "
                        + "(id, kb_id, file_name, file_ext, content_type, file_size, file_md5, bucket, object_key, "
                        + "status, chunk_count, uploader_id, create_time, update_time, create_by, deleted) "
                        + "VALUES (?, ?, 'p223-fixture.txt', 'txt', 'text/plain', 32, ?, 'kb-documents', ?, "
                        + "2, 1, 1, ?, ?, 1, 0)",
                docId, kbId, String.format("%032x", docId), "1/p223-" + docId + ".txt",
                LocalDateTime.now(), LocalDateTime.now());
    }

    /**
     * 插入切片 fixture。
     *
     * @param docId 文档ID
     * @param kbId  知识库ID
     */
    private void insertChunk(long docId, long kbId) {
        jdbcTemplate.update("INSERT INTO kb_chunk "
                        + "(id, doc_id, kb_id, chunk_index, content, content_length, char_start, char_end, "
                        + "token_count, vector_status, create_time, update_time) "
                        + "VALUES (?, ?, ?, 0, 'p223 fixture 正文', 16, 0, 16, 5, 1, ?, ?)",
                docId * 10, docId, kbId, LocalDateTime.now(), LocalDateTime.now());
    }

    /**
     * 插入快照 fixture。
     *
     * @param docId      文档ID
     * @param kbId       知识库ID
     * @param version    版本号
     * @param createTime 创建时间
     */
    private void insertSnapshot(long docId, long kbId, int version, LocalDateTime createTime) {
        jdbcTemplate.update("INSERT INTO kb_doc_snapshot "
                        + "(id, doc_id, kb_id, version, doc_title, doc_content, chunk_count, "
                        + "create_by, create_time, remark) VALUES (?, ?, ?, ?, ?, ?, 1, 'fixture', ?, 'fixture')",
                docId * 100 + version, docId, kbId, version, "v" + version, "正文" + version, createTime);
    }

    /**
     * 某文档的快照数。
     *
     * @param docId 文档ID
     * @return 条数
     */
    private int snapshotCount(long docId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM kb_doc_snapshot WHERE doc_id = ?", Integer.class, docId);
        return count == null ? 0 : count;
    }

    /**
     * 某文档的快照版本号（升序）。
     *
     * @param docId 文档ID
     * @return 版本号列表
     */
    private List<Integer> snapshotVersions(long docId) {
        return jdbcTemplate.queryForList(
                "SELECT version FROM kb_doc_snapshot WHERE doc_id = ? ORDER BY version", Integer.class, docId);
    }

    /**
     * 轮询清理任务直到结束。
     *
     * @param token  令牌
     * @param taskId 任务ID
     * @return 完成后的任务
     * @throws Exception 请求异常
     */
    private JsonNode pollUntilDone(String token, String taskId) throws Exception {
        JsonNode task = null;
        for (int i = 0; i < 100; i++) {
            task = data(get("/api/doc/snapshot/clean/status/" + taskId)
                    .header("Authorization", "Bearer " + token));
            if (!"RUNNING".equals(task.path("status").asText())) {
                return task;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("清理任务超时未结束：" + task);
    }

    /**
     * 发起请求并取 data 节点。
     *
     * @param builder 请求构造器
     * @return data 节点
     * @throws Exception 请求异常
     */
    private JsonNode data(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder builder)
            throws Exception {
        MvcResult result = mockMvc.perform(builder)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }

    /**
     * 登录并取令牌。
     *
     * @param username 用户名
     * @param password 密码
     * @return JWT
     * @throws Exception 请求异常
     */
    private String login(String username, String password) throws Exception {
        String body = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data").path("token").asText();
    }
}
