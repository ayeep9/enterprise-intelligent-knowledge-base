package com.enterprise.kb.audit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P2-20】审计日志业务维度筛选验收测试。
 *
 * <p>覆盖：<b>按 kbId / docId 单独与组合筛选</b>、<b>不传条件时历史 NULL 记录不被错误过滤</b>、
 * <b>CSV 导出新增两列且跟随筛选</b>、<b>原有权限（仅管理员）不变</b>、<b>库表结构自检</b>。</p>
 *
 * <p><b>为什么用"历史固定时间窗"</b>：审计表是全库共享的流水表（本地库已有数千条历史记录），
 * 若按"最近 N 分钟"筛选，会把其它测试留下的记录一起算进来。这里把 fixture 固定写入
 * <b>2025-06-01</b> 这一不可能有真实数据的时间窗，查询时用同窗口收窄，从而做逐字段精确断言。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest
@AutoConfigureMockMvc
@DisplayName("P2-20：审计日志业务维度筛选")
@org.junit.jupiter.api.Tag("integration")
class AuditFilterTest {

    /** fixture 使用的知识库 / 文档ID（远离真实雪花ID，便于识别与清理） */
    private static final long KB_A = 9876543210001L;
    private static final long KB_B = 9876543210002L;
    private static final long DOC_A = 9876543211001L;
    private static final long DOC_B = 9876543211002L;

    /** 固定时间窗（fixture 全部落在其中） */
    private static final String WINDOW_START = "2025-06-01 00:00:00";
    private static final String WINDOW_END = "2025-06-01 23:59:59";

    private static final long FIXTURE_ID_BASE = 997_000_000_000_000_000L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void prepareFixtures() {
        deleteFixtures();
        // 1) KB_A + DOC_A
        insertAudit(FIXTURE_ID_BASE + 1, KB_A, DOC_A, "DOCUMENT", "DELETE_DOC", 10);
        // 2) KB_A + DOC_B
        insertAudit(FIXTURE_ID_BASE + 2, KB_A, DOC_B, "DOCUMENT", "GET_DOWNLOAD", 20);
        // 3) KB_B + DOC_B
        insertAudit(FIXTURE_ID_BASE + 3, KB_B, DOC_B, "DOCUMENT", "RESTORE_DOC", 30);
        // 4) 历史存量：kb_id / doc_id 均为 NULL
        insertAudit(FIXTURE_ID_BASE + 4, null, null, "DOCUMENT", "LEGACY_ACTION", 40);
        // 5) 仅知识库维度（无文档）
        insertAudit(FIXTURE_ID_BASE + 5, KB_A, null, "KB", "UPDATE_KB", 50);
    }

    @AfterEach
    void cleanFixtures() {
        deleteFixtures();
    }

    // ==================================================================
    // TC-F1：单独筛选
    // ==================================================================

    @Test
    @DisplayName("TC-F1：仅按 kbId 筛选，命中该知识库的全部记录（精确匹配）")
    void shouldFilterByKbIdOnly() throws Exception {
        JsonNode page = listPage("kbId", String.valueOf(KB_A));

        assertThat(page.path("total").asLong()).as("KB_A 共 3 条（DOC_A/DOC_B/无文档）").isEqualTo(3L);
        assertThat(ids(page)).containsExactlyInAnyOrder(
                FIXTURE_ID_BASE + 1, FIXTURE_ID_BASE + 2, FIXTURE_ID_BASE + 5);
        assertThat(page.path("records").get(0).path("kbId").asLong()).isEqualTo(KB_A);
    }

    @Test
    @DisplayName("TC-F1：仅按 docId 筛选，命中该文档的全部记录")
    void shouldFilterByDocIdOnly() throws Exception {
        JsonNode page = listPage("docId", String.valueOf(DOC_B));

        assertThat(page.path("total").asLong()).as("DOC_B 共 2 条（分属 KB_A 与 KB_B）").isEqualTo(2L);
        assertThat(ids(page)).containsExactlyInAnyOrder(FIXTURE_ID_BASE + 2, FIXTURE_ID_BASE + 3);
    }

    @Test
    @DisplayName("TC-F1：kbId + docId 组合筛选，结果收敛到唯一记录")
    void shouldFilterByKbIdAndDocId() throws Exception {
        JsonNode page = listPage("kbId", String.valueOf(KB_A), "docId", String.valueOf(DOC_B));

        assertThat(page.path("total").asLong()).isEqualTo(1L);
        JsonNode row = page.path("records").get(0);
        assertThat(row.path("id").asLong()).isEqualTo(FIXTURE_ID_BASE + 2);
        assertThat(row.path("kbId").asLong()).isEqualTo(KB_A);
        assertThat(row.path("docId").asLong()).isEqualTo(DOC_B);
    }

    // ==================================================================
    // TC-F2：不传条件时不过滤（历史 NULL 记录不被误伤）
    // ==================================================================

    @Test
    @DisplayName("TC-F2：不传 kbId/docId 时不做该条件过滤，历史 NULL 记录照常返回")
    void shouldNotFilterWhenParametersAbsent() throws Exception {
        JsonNode page = listPage();

        assertThat(page.path("total").asLong()).as("窗口内 5 条全部返回（含 NULL 行）").isEqualTo(5L);
        assertThat(ids(page)).contains(FIXTURE_ID_BASE + 4);
        JsonNode legacy = findById(page, FIXTURE_ID_BASE + 4);
        assertThat(legacy.path("kbId").isMissingNode() || legacy.path("kbId").isNull())
                .as("历史记录 kbId 为 NULL（响应体按 non_null 约定省略或为 null）").isTrue();
    }

    @Test
    @DisplayName("TC-F2：一旦传入 kbId 过滤，NULL 记录被正确排除（边界不误命中）")
    void shouldExcludeNullRowsWhenFiltered() throws Exception {
        JsonNode page = listPage("kbId", String.valueOf(KB_B));

        assertThat(page.path("total").asLong()).isEqualTo(1L);
        assertThat(ids(page)).doesNotContain(FIXTURE_ID_BASE + 4);
    }

    // ==================================================================
    // TC-F3：CSV 导出
    // ==================================================================

    @Test
    @DisplayName("TC-F3：导出 CSV 含知识库ID、文档ID 两列，且内容跟随筛选条件")
    void shouldExportCsvWithSubjectColumns() throws Exception {
        String admin = login("admin", "123456");

        MvcResult result = mockMvc.perform(get("/api/audit/log/export")
                        .param("startTime", WINDOW_START)
                        .param("endTime", WINDOW_END)
                        .param("kbId", String.valueOf(KB_A))
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andReturn();

        String csv = new String(result.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
        List<String> lines = csv.lines().toList();

        assertThat(csv).as("UTF-8 BOM 保留（Excel 直接打开不乱码）").startsWith("\uFEFF");
        assertThat(lines.get(0))
                .as("表头新增两列且位于业务对象名称之后")
                .contains("业务对象ID,业务对象名称,知识库ID,文档ID,操作结果");
        assertThat(lines).as("表头 + 3 条 KB_A 记录").hasSize(4);
        assertThat(lines.get(1)).contains(String.valueOf(KB_A));
        assertThat(csv).contains(String.valueOf(DOC_A)).contains(String.valueOf(DOC_B));
        assertThat(csv).as("NULL 行不在筛选结果中").doesNotContain("LEGACY_ACTION");
    }

    // ==================================================================
    // TC-F4：权限不变（仅管理员）
    // ==================================================================

    @Test
    @DisplayName("TC-F4：权限沿用原有权限码——只读账号查询与导出均返回 20002")
    void shouldReuseExistingPermissions() throws Exception {
        String viewer = login("viewer", "123456");

        mockMvc.perform(get("/api/audit/log/list")
                        .param("kbId", String.valueOf(KB_A))
                        .header("Authorization", "Bearer " + viewer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20002));

        mockMvc.perform(get("/api/audit/log/export")
                        .param("kbId", String.valueOf(KB_A))
                        .header("Authorization", "Bearer " + viewer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20002));
    }

    // ==================================================================
    // TC-F5：库表结构自检（迁移脚本的落点）
    // ==================================================================

    @Test
    @DisplayName("TC-F5：审计表已具备 kb_id / doc_id 冗余列与 idx_audit_kb_doc 联合索引")
    void schemaShouldHaveSubjectColumnsAndIndex() {
        Integer columns = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() "
                        + "AND TABLE_NAME = 'sys_operation_audit_log' AND COLUMN_NAME IN ('kb_id', 'doc_id')",
                Integer.class);
        assertThat(columns).as("kb_id 与 doc_id 两列应已存在").isEqualTo(2);

        String indexColumns = jdbcTemplate.queryForObject(
                "SELECT GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) FROM information_schema.STATISTICS "
                        + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sys_operation_audit_log' "
                        + "AND INDEX_NAME = 'idx_audit_kb_doc'",
                String.class);
        assertThat(indexColumns).as("索引列顺序应为 (kb_id, doc_id, operate_time)").isEqualTo("kb_id,doc_id,operate_time");
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    /**
     * 查询审计日志（固定时间窗，可选附加 kbId / docId）。
     *
     * @param keyValues 键值对（如 "kbId", "123"）
     * @return data 节点
     * @throws Exception 请求失败
     */
    private JsonNode listPage(String... keyValues) throws Exception {
        String admin = login("admin", "123456");
        var request = get("/api/audit/log/list")
                .param("startTime", WINDOW_START)
                .param("endTime", WINDOW_END)
                .param("size", "100")
                .header("Authorization", "Bearer " + admin);
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            request = request.param(keyValues[i], keyValues[i + 1]);
        }
        String body = mockMvc.perform(request)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data");
    }

    /**
     * 取出结果中的日志ID集合。
     *
     * @param page 分页节点
     * @return ID 集合
     */
    private Set<Long> ids(JsonNode page) {
        Set<Long> result = new HashSet<>();
        page.path("records").forEach(node -> result.add(node.path("id").asLong()));
        return result;
    }

    /**
     * 按ID查找记录。
     *
     * @param page 分页节点
     * @param id   日志ID
     * @return 记录节点（不存在时返回 MissingNode）
     */
    private JsonNode findById(JsonNode page, long id) {
        for (JsonNode node : page.path("records")) {
            if (node.path("id").asLong() == id) {
                return node;
            }
        }
        return page.path("records").path(-1);
    }

    /**
     * 插入一条审计 fixture。
     *
     * @param id     日志ID
     * @param kbId   知识库ID（可空）
     * @param docId  文档ID（可空）
     * @param module 模块
     * @param action 操作类型
     * @param minutesAgo 相对 2025-06-01 10:00 的分钟偏移
     */
    private void insertAudit(long id, Long kbId, Long docId, String module, String action, int minutesAgo) {
        LocalDateTime operateTime = LocalDateTime.of(2025, 6, 1, 10, 0).minusMinutes(minutesAgo);
        jdbcTemplate.update("INSERT INTO sys_operation_audit_log "
                        + "(id, operator_id, operator_name, operate_time, operate_ip, user_agent, module, action, "
                        + "target_id, target_name, kb_id, doc_id, result, duration_ms) "
                        + "VALUES (?, 1, 'admin', ?, '127.0.0.1', 'junit', ?, ?, ?, ?, ?, ?, 'SUCCESS', 5)",
                id, operateTime, module, action, id, "fixture-" + id, kbId, docId);
    }

    /**
     * 清理 fixture（幂等）。
     */
    private void deleteFixtures() {
        jdbcTemplate.update("DELETE FROM sys_operation_audit_log WHERE id BETWEEN ? AND ?",
                FIXTURE_ID_BASE + 1, FIXTURE_ID_BASE + 99);
    }

    /**
     * 登录并取令牌。
     *
     * @param username 登录名
     * @param password 密码
     * @return JWT
     * @throws Exception 请求失败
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
