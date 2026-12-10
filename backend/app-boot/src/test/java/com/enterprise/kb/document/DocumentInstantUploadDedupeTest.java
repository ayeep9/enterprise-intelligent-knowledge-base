package com.enterprise.kb.document;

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
 * 秒传并发击穿修复的验收测试（TC1～TC4）。
 *
 * <p><b>缺陷</b>：秒传是应用层"先查后插"——
 * {@code SELECT ... WHERE kb_id = ? AND file_md5 = ? AND deleted = 0} 查不到再 INSERT。
 * 并发上传同一个文件时多个请求可同时通过第一步查询、一起 INSERT，
 * 产生多条同 {@code (kb_id, file_md5)} 的存活文档（秒传去重被击穿）。</p>
 *
 * <p><b>修复</b>：数据库层加"存活行内容唯一"约束 —— 生成列
 * {@code alive_file_md5 = IF(deleted = 0, file_md5, NULL)} + 唯一索引
 * {@code uk_kb_alive_file_md5(kb_id, alive_file_md5)}；应用层
 * {@code DocumentService#insertDocumentDeduped} 捕获 1062 后按当前读重查并
 * <b>复用已存在文档</b>，全部并发请求返回同一个文档ID，不向用户抛错。
 * 详见 {@code db/07-unique-key-alive-file-md5.sql} 与
 * {@code docs/p1/p1-08-instant-upload-race.md}。</p>
 *
 * <p><b>事务说明</b>：并发用例需要真实提交才能被其它线程看见，因此本类不使用测试事务，
 * 统一在结束时物理清理测试数据。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest
@AutoConfigureMockMvc
@DisplayName("P1-⑧：秒传并发击穿（同知识库同 md5 存活文档唯一）")
@org.junit.jupiter.api.Tag("integration")
class DocumentInstantUploadDedupeTest {

    private static final String FILE_NAME = "same-file.txt";
    private static final String CONTENT = "同一份文件内容（并发秒传去重验收）";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    // ==================================================================
    // TC1：单线程上传同文件两次 → 命中秒传，只产生 1 条记录
    // ==================================================================

    @Test
    @DisplayName("TC1：同文件连续上传两次应命中秒传，仅 1 条存活文档且返回同一 ID")
    void sequentialUploadSameFileShouldHitInstantUpload() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, uniqueName("TC1秒传"));
        try {
            UploadResult first = upload(token, kbId, FILE_NAME, CONTENT);
            UploadResult second = upload(token, kbId, FILE_NAME, CONTENT);

            assertThat(first.code).as("首次上传应成功").isZero();
            assertThat(second.code).as("第二次上传应命中秒传（成功）").isZero();
            assertThat(second.id).as("秒传必须返回同一个文档ID").isEqualTo(first.id);
            assertThat(aliveCount(kbId)).as("只应产生 1 条存活文档").isEqualTo(1);
            assertThat(kbDocCount(token, kbId)).as("doc_count 应为 1（秒传不重复计数）").isEqualTo(1);
        } finally {
            purge(kbId);
        }
    }

    // ==================================================================
    // TC2：4 线程并发上传同一个文件 → 仅 1 条存活文档，全部返回同一 ID
    // ==================================================================

    @Test
    @DisplayName("TC2：4 线程并发上传同一文件应只落 1 条存活文档，且全部请求返回同一文档ID")
    void concurrentUploadSameFileShouldPersistExactlyOneDocument() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, uniqueName("TC2并发秒传"));
        try {
            List<UploadResult> results = concurrentUpload(token, kbId, FILE_NAME, CONTENT, 4);

            assertThat(results).as("并发请求都应成功（失败方复用已存在文档），results=%s", codes(results))
                    .allMatch(result -> result.code() == 0);
            assertThat(results.stream().map(UploadResult::id).distinct().count())
                    .as("全部请求必须返回同一个文档ID，results=%s", codes(results))
                    .isEqualTo(1);
            assertThat(aliveCount(kbId)).as("最终存活文档必须恰好 1 条").isEqualTo(1);
            assertThat(kbDocCount(token, kbId)).as("doc_count 应为 1（未重复计数）").isEqualTo(1);
            System.out.printf("[秒传并发] 4 线程同文件上传 → 存活 %d 条，返回ID数 %d 个%n",
                    aliveCount(kbId), results.stream().map(UploadResult::id).distinct().count());
        } finally {
            purge(kbId);
        }
    }

    // ==================================================================
    // TC3：上传 → 逻辑删除 → 再次上传同文件 → 新建文档（历史行不阻塞）
    // ==================================================================

    @Test
    @DisplayName("TC3：逻辑删除后再次上传同一文件应新建文档，历史行不阻塞秒传重建")
    void reuploadAfterLogicalDeleteShouldCreateNewDocument() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, uniqueName("TC3删除重建"));
        try {
            UploadResult first = upload(token, kbId, FILE_NAME, CONTENT);
            assertThat(first.code).isZero();
            assertThat(deleteDocument(token, first.id)).as("逻辑删除应成功").isZero();

            UploadResult second = upload(token, kbId, FILE_NAME, CONTENT);
            assertThat(second.code).as("删除后再次上传同文件应成功").isZero();
            assertThat(second.id).as("应新建文档（不复用已删除行）").isNotEqualTo(first.id);
            assertThat(aliveCount(kbId)).as("存活 1 条").isEqualTo(1);
            assertThat(deletedCount(kbId)).as("已删除历史 1 条").isEqualTo(1);
            assertThat(kbDocCount(token, kbId)).as("doc_count 与存活行一致").isEqualTo(1);
        } finally {
            purge(kbId);
        }
    }

    // ==================================================================
    // TC4：不同知识库上传相同 md5 文件 → 各自独立，互不影响
    // ==================================================================

    @Test
    @DisplayName("TC4：不同知识库上传相同内容应各自独立成功")
    void sameFileInDifferentKnowledgeBasesShouldBeIndependent() throws Exception {
        String token = login("admin", "123456");
        String prefix = uniqueName("TC4跨库");
        long kbA = createKnowledgeBase(token, prefix + "-A");
        long kbB = createKnowledgeBase(token, prefix + "-B");
        try {
            UploadResult inA = upload(token, kbA, FILE_NAME, CONTENT);
            UploadResult inB = upload(token, kbB, FILE_NAME, CONTENT);

            assertThat(inA.code).as("库A 上传应成功").isZero();
            assertThat(inB.code).as("库B 上传同内容也应成功").isZero();
            assertThat(inB.id).as("两个库的文档互相独立").isNotEqualTo(inA.id);
            assertThat(aliveCount(kbA)).as("库A 存活 1 条").isEqualTo(1);
            assertThat(aliveCount(kbB)).as("库B 存活 1 条").isEqualTo(1);
            assertThat(kbDocCount(token, kbA)).isEqualTo(1);
            assertThat(kbDocCount(token, kbB)).isEqualTo(1);
        } finally {
            purge(kbA);
            purge(kbB);
        }
    }

    // ==================================================================
    // 测试辅助
    // ==================================================================

    /** 上传结果（业务码 + 文档ID） */
    private record UploadResult(int code, long id) {
    }

    /**
     * 提取业务码列表（用于断言消息展示）。
     *
     * @param results 结果
     * @return 业务码列表
     */
    private List<Integer> codes(List<UploadResult> results) {
        return results.stream().map(UploadResult::code).toList();
    }

    /**
     * 唯一名称。
     *
     * @param prefix 前缀
     * @return 名称
     */
    private String uniqueName(String prefix) {
        return prefix + "-" + System.nanoTime();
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

    /**
     * 创建知识库。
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
                        .content("{\"name\":\"" + name + "\",\"visibility\":0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data").path("id").asLong();
    }

    /**
     * 直传文档。
     *
     * @param token    令牌
     * @param kbId     知识库ID
     * @param fileName 文件名
     * @param content  内容
     * @return 上传结果
     * @throws Exception 请求失败
     */
    private UploadResult upload(String token, long kbId, String fileName, String content) throws Exception {
        String body = mockMvc.perform(multipart("/api/documents/upload/simple")
                        .file(new MockMultipartFile("file", fileName, "text/plain",
                                content.getBytes(StandardCharsets.UTF_8)))
                        .param("kbId", String.valueOf(kbId))
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode node = objectMapper.readTree(body);
        int code = node.path("code").asInt();
        return new UploadResult(code, code == 0 ? node.path("data").path("id").asLong() : 0L);
    }

    /**
     * 逻辑删除文档。
     *
     * @param token 令牌
     * @param docId 文档ID
     * @return 业务码
     * @throws Exception 请求失败
     */
    private int deleteDocument(String token, long docId) throws Exception {
        String body = mockMvc.perform(delete("/api/documents/" + docId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("code").asInt();
    }

    /**
     * 并发上传同一文件（同 kb_id、同 md5）。
     *
     * @param token    令牌
     * @param kbId     知识库ID
     * @param fileName 文件名
     * @param content  内容
     * @param threads  线程数
     * @return 各请求结果
     * @throws Exception 执行失败
     */
    private List<UploadResult> concurrentUpload(String token, long kbId, String fileName,
                                                String content, int threads) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<UploadResult>> futures = new ArrayList<>(threads);
        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return upload(token, kbId, fileName, content);
                }));
            }
            start.countDown();
            List<UploadResult> results = new ArrayList<>(threads);
            for (Future<UploadResult> future : futures) {
                results.add(future.get(60, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 读取知识库列表中的 docCount（知识库没有单条详情接口）。
     *
     * @param token 令牌
     * @param kbId  知识库ID
     * @return docCount；未找到返回 -1
     * @throws Exception 请求失败
     */
    private int kbDocCount(String token, long kbId) throws Exception {
        String body = mockMvc.perform(get("/api/knowledge-bases")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        for (JsonNode node : objectMapper.readTree(body).path("data")) {
            if (node.path("id").asLong() == kbId) {
                return node.path("docCount").asInt();
            }
        }
        return -1;
    }

    private int aliveCount(long kbId) {
        return count("SELECT COUNT(1) FROM kb_document WHERE kb_id = ? AND deleted = 0", kbId);
    }

    private int deletedCount(long kbId) {
        return count("SELECT COUNT(1) FROM kb_document WHERE kb_id = ? AND deleted = 1", kbId);
    }

    /**
     * 物理清理测试数据。
     *
     * @param kbId 知识库ID
     */
    private void purge(long kbId) {
        jdbcTemplate.update("DELETE FROM kb_chunk WHERE doc_id IN (SELECT id FROM kb_document WHERE kb_id = ?)", kbId);
        jdbcTemplate.update("DELETE FROM kb_document WHERE kb_id = ?", kbId);
        jdbcTemplate.update("DELETE FROM kb_member WHERE kb_id = ?", kbId);
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id = ?", kbId);
    }

    /**
     * 统计计数（绕过逻辑删除过滤）。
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
