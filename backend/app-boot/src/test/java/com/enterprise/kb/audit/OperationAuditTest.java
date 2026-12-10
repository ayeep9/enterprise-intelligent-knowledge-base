package com.enterprise.kb.audit;

import com.fasterxml.jackson.databind.JsonNode;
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
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P2-14】操作审计日志验收测试（TC-A1～TC-A4；TC-A5 回归见文档）。
 *
 * <p>审计写入是<b>异步</b>的，因此用例统一"发起高危操作 → 轮询审计表/接口直到出现记录"。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {"kb.vector.gc.enabled=false"})
@AutoConfigureMockMvc
@DisplayName("P2-14：系统操作审计日志")
@org.junit.jupiter.api.Tag("integration")
class OperationAuditTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    // ==================================================================
    // TC-A1：知识库删除/恢复操作被自动审计（含操作人、IP、前后快照、结果成功）
    // ==================================================================

    @Test
    @DisplayName("TC-A1：执行知识库删除与恢复，AOP 自动写入审计日志（含操作人/IP/前后快照/成功）")
    void auditShouldCaptureKnowledgeBaseRestore() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, "AUDIT-TC-A1-" + System.nanoTime());
        try {
            // 删除知识库（进入回收站）
            mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                            .delete("/api/knowledge-bases/" + kbId)
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0));

            // 恢复知识库（该接口带 @AuditLog(module=RECYCLE, action=RESTORE_KB, snapshotType=KB)）
            mockMvc.perform(post("/api/kb/recycle/" + kbId + "/restore")
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0));

            Map<String, Object> row = waitAudit("RECYCLE", "RESTORE_KB", kbId);
            assertThat(row).as("恢复知识库应产生审计记录").isNotNull();
            assertThat(row.get("operator_id")).as("操作人ID").isNotNull();
            assertThat(String.valueOf(row.get("operator_name"))).contains("admin");
            assertThat(String.valueOf(row.get("operate_ip"))).as("操作IP应被采集").isNotBlank();
            assertThat(String.valueOf(row.get("result"))).isEqualTo("SUCCESS");
            assertThat(String.valueOf(row.get("before_snapshot")))
                    .as("执行前快照应包含知识库关键字段（删除态）").contains("\"name\"").contains("\"deleted\":1");
            assertThat(String.valueOf(row.get("after_snapshot"))).as("操作后快照应包含业务返回值").contains("RESTORE");
            assertThat(((Number) row.get("duration_ms")).longValue()).isGreaterThanOrEqualTo(0L);
        } finally {
            purge(kbId);
        }
    }

    // ==================================================================
    // TC-A2：业务异常也记录，结果 FAIL + 错误信息
    // ==================================================================

    @Test
    @DisplayName("TC-A2：业务操作抛异常时审计仍记录，结果标记 FAIL 并附错误信息")
    void auditShouldCaptureFailure() throws Exception {
        String token = login("admin", "123456");
        long missingId = 999_999_999L;
        jdbcTemplate.update("DELETE FROM sys_operation_audit_log WHERE target_id = ?", missingId);

        // 死信单条重试（已埋点）：不存在的ID → 业务抛 10003
        String body = mockMvc.perform(post("/api/vector/dead-letters/" + missingId + "/retry")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(objectMapper.readTree(body).path("code").asInt()).isEqualTo(10003);

        Map<String, Object> row = waitAudit("DEAD_LETTER", "RETRY", missingId);
        assertThat(row).as("失败操作也应产生审计记录").isNotNull();
        assertThat(String.valueOf(row.get("result"))).isEqualTo("FAIL");
        assertThat(String.valueOf(row.get("error_msg")))
                .as("错误信息应包含异常类型与消息").contains("BusinessException").contains("死信");
    }

    // ==================================================================
    // TC-A3：分页/筛选/详情/导出（含 1000 条上限）
    // ==================================================================

    @Test
    @DisplayName("TC-A3：审计日志分页筛选、详情与导出（导出上限 1000 条生效）")
    void auditQueryDetailAndExport() throws Exception {
        String token = login("admin", "123456");
        // 先确保有数据
        long kbId = createKnowledgeBase(token, "AUDIT-TC-A3-" + System.nanoTime());
        try {
            mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                            .delete("/api/knowledge-bases/" + kbId)
                            .header("Authorization", "Bearer " + token));
            mockMvc.perform(post("/api/kb/recycle/" + kbId + "/restore")
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk());
            assertThat(waitAudit("RECYCLE", "RESTORE_KB", kbId)).isNotNull();

            // 分页 + 模块筛选
            String listBody = mockMvc.perform(get("/api/audit/log/list?module=RECYCLE&current=1&size=5")
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            JsonNode records = objectMapper.readTree(listBody).path("data").path("records");
            assertThat(records.size()).isGreaterThan(0);
            assertThat(records.size()).isLessThanOrEqualTo(5);
            long logId = records.get(0).path("id").asLong();

            // 详情含快照
            mockMvc.perform(get("/api/audit/log/" + logId).header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andExpect(jsonPath("$.data.id").value(logId));

            // 导出：CSV 带表头，行数不超过 1000+1
            byte[] csv = mockMvc.perform(get("/api/audit/log/export?module=RECYCLE")
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsByteArray();
            String text = new String(csv, StandardCharsets.UTF_8);
            assertThat(text).as("应带 UTF-8 BOM 与表头").startsWith("\uFEFF").contains("日志ID,操作人");
            List<String> lines = text.lines().toList();
            assertThat(lines.size()).as("导出条数不超过 1000 行（含表头最多 1001）").isLessThanOrEqualTo(1001);
        } finally {
            purge(kbId);
        }
    }

    // ==================================================================
    // TC-A4：普通用户访问 → 20002
    // ==================================================================

    @Test
    @DisplayName("TC-A4：普通用户访问审计日志接口返回 20002")
    void plainUserShouldBeRejected() throws Exception {
        String viewer = login("viewer", "123456");
        assertThat(codeOfGet(viewer, "/api/audit/log/list")).isEqualTo(20002);
        assertThat(codeOfGet(viewer, "/api/audit/log/1")).isEqualTo(20002);
        assertThat(codeOfGet(viewer, "/api/audit/log/export")).isEqualTo(20002);
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    private int codeOfGet(String token, String path) throws Exception {
        String body = mockMvc.perform(get(path).header("Authorization", "Bearer " + token))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("code").asInt();
    }

    /** 轮询审计表，等待异步写入完成（最多 8 秒） */
    private Map<String, Object> waitAudit(String module, String action, Long targetId) throws InterruptedException {
        for (int i = 0; i < 40; i++) {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT * FROM sys_operation_audit_log WHERE module = ? AND action = ? AND target_id = ? "
                            + "ORDER BY operate_time DESC LIMIT 1", module, action, targetId);
            if (!rows.isEmpty()) {
                return rows.get(0);
            }
            Thread.sleep(200L);
        }
        return null;
    }

    private String login(String username, String password) throws Exception {
        String body = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data").path("token").asText();
    }

    private long createKnowledgeBase(String token, String name) throws Exception {
        String body = mockMvc.perform(post("/api/knowledge-bases")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\",\"visibility\":0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data").path("id").asLong();
    }

    private void purge(long kbId) {
        jdbcTemplate.update("DELETE FROM kb_document WHERE kb_id = ?", kbId);
        jdbcTemplate.update("DELETE FROM kb_member WHERE kb_id = ?", kbId);
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id = ?", kbId);
    }
}
