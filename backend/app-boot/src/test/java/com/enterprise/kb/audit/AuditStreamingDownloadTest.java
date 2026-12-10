package com.enterprise.kb.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import com.enterprise.kb.storage.ObjectStorageClient;
import com.enterprise.kb.storage.StorageProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P2-17】文件下载接口 + 审计切面的端到端验收测试（问题 A）。
 *
 * <p><b>缺陷复现路径</b>：{@code GET /api/documents/{id}/download} 返回
 * {@code ResponseEntity<InputStreamResource>}，被 {@code DocumentController} 的类级
 * {@code @AuditLog} 拦截；执行后快照走 Jackson 序列化并读取了输入流，
 * 于是 Spring 写响应时抛 {@code IllegalStateException: InputStream has already been read}，
 * 下载接口 500（这是 P2-16 全量回归时在 {@code DocumentApiTest} 上暴露的存量缺陷）。</p>
 *
 * <p>本类同时验证"修好了"和"没修坏"：文件字节完整回传，且审计记录里
 * 操作人、耗时、执行前快照、入参摘要照旧，只有 body 快照被替换为可自证的跳过标记。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.minio.bucket=kb-documents-test",
        "kb.vector.gc.enabled=false"
})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("P2-17：下载接口流式返回 + 审计记录")
@org.junit.jupiter.api.Tag("integration")
class AuditStreamingDownloadTest {

    private static final long PRIVATE_KB_ID = 1L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectStorageClient storageClient;

    @Autowired
    private StorageProperties storageProperties;

    /** 本次测试创建的文档ID，用于清理 */
    private final List<Long> createdDocumentIds = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        for (Long documentId : createdDocumentIds) {
            jdbcTemplate.update("DELETE FROM sys_operation_audit_log WHERE target_id = ?", documentId);
            jdbcTemplate.update("DELETE FROM kb_document_parse_task WHERE doc_id = ?", documentId);
            jdbcTemplate.update("DELETE FROM kb_document_parse_dl WHERE doc_id = ?", documentId);
            jdbcTemplate.update("DELETE FROM kb_chunk WHERE doc_id = ?", documentId);
            jdbcTemplate.update("DELETE FROM kb_document WHERE id = ?", documentId);
        }
        createdDocumentIds.clear();
        jdbcTemplate.update(
                "UPDATE kb_knowledge_base SET doc_count = "
                        + "(SELECT COUNT(*) FROM kb_document WHERE kb_id = ? AND deleted = 0) WHERE id = ?",
                PRIVATE_KB_ID, PRIVATE_KB_ID);
    }

    @AfterAll
    void tearDown() {
        wipeTestBucket();
    }

    // ==================================================================
    // TC-A5：下载不再报 InputStream 已读取，且审计照常记录
    // ==================================================================

    @Test
    @DisplayName("TC-A5：下载接口正常回传文件字节，审计记录不含 body 快照但保留其余信息")
    void downloadShouldStreamFileAndStillBeAudited() throws Exception {
        String token = login("admin", "123456");
        String content = "P2-17 下载验证：年假需提前三个工作日申请，病假需提供医院证明。";
        long documentId = uploadText(token, "P2-17下载.txt", content.getBytes(StandardCharsets.UTF_8));

        MvcResult downloaded = mockMvc.perform(get("/api/documents/" + documentId + "/download")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CONTENT_DISPOSITION, containsString("attachment")))
                .andReturn();

        assertThat(downloaded.getResponse().getContentAsByteArray())
                .as("响应体必须是对象存储里的原始字节（修复前这里会 500）")
                .isEqualTo(content.getBytes(StandardCharsets.UTF_8));
        assertThat(downloaded.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .as("不应把统一响应体或异常信息当成文件内容返回")
                .doesNotContain("InputStream has already been read");

        // 审计是异步落库的：轮询等待该文档的下载审计记录
        Map<String, Object> row = waitAudit("DOCUMENT", "GET_DOWNLOAD", documentId);
        assertThat(row).as("下载接口的审计记录必须照常写入").isNotNull();
        assertThat(String.valueOf(row.get("result"))).isEqualTo("SUCCESS");
        assertThat(row.get("operator_id")).as("操作人信息保留").isNotNull();
        assertThat(String.valueOf(row.get("operator_name"))).contains("admin");
        assertThat(((Number) row.get("duration_ms")).longValue()).as("耗时保留").isGreaterThanOrEqualTo(0L);
        assertThat(String.valueOf(row.get("before_snapshot")))
                .as("执行前对象快照与入参摘要保留")
                .contains("\"fileName\"").contains("args=");
        assertThat(String.valueOf(row.get("after_snapshot")))
                .as("body 快照被跳过，并留下可自证的说明（而不是静默为空）")
                .contains("snapshotSkipped");
        assertThat(String.valueOf(row.get("error_msg"))).as("不应记录异常").isEqualTo("null");
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    /**
     * 轮询审计表，等待异步写入完成（最多 8 秒）。
     *
     * @param module   模块
     * @param action   操作类型
     * @param targetId 业务对象ID
     * @return 审计行；超时返回 null
     * @throws InterruptedException 等待被中断
     */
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

    /**
     * 上传文本文件并登记待清理的文档ID。
     *
     * @param token    令牌
     * @param fileName 文件名
     * @param bytes    文件内容
     * @return 文档ID
     * @throws Exception 请求失败
     */
    private long uploadText(String token, String fileName, byte[] bytes) throws Exception {
        String body = mockMvc.perform(multipart("/api/documents/upload/simple")
                        .file(new MockMultipartFile("file", fileName, "text/plain", bytes))
                        .param("kbId", String.valueOf(PRIVATE_KB_ID))
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long documentId = objectMapper.readTree(body).path("data").path("id").asLong();
        assertThat(documentId).isPositive();
        createdDocumentIds.add(documentId);
        return documentId;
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

    /**
     * 清空测试桶。
     */
    private void wipeTestBucket() {
        try {
            // 【P2-30】通过统一抽象层清理测试对象，业务/测试侧不再直接依赖 MinIO SDK
            for (String key : storageClient.listObjectKeys(null)) {
                storageClient.delete(key);
            }
        } catch (Exception ex) {
            System.out.println("[AuditStreamingDownloadTest] 清理测试桶失败（忽略）：" + ex.getMessage());
        }
    }
}
