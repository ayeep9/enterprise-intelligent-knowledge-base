package com.enterprise.kb.document;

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
 * kb_document「同一知识库内同名文件」边界行为测试（任务A 的落地部分）。
 *
 * <p><b>业务口径结论：允许同名存活文档</b>。证据与理由见
 * {@code docs/p1/p1-06-doc-same-name-evaluation.md}：</p>
 * <ol>
 *   <li>文档身份是雪花 id + 内容 MD5，文件名只是展示属性；表内没有目录/路径维度，
 *       文件名不承担标识职责；</li>
 *   <li>{@code DocumentService#simpleUpload} 只按 {@code (kb_id, file_md5)} 做秒传判定，
 *       从不校验文件名 → 同名上传是<b>设计允许</b>的合法流程（如同名不同版本、修订稿）；</li>
 *   <li>"替换同名文件"的受支持路径是「删除 → 再上传」，该路径在逻辑删除修复后已可用。</li>
 * </ol>
 *
 * <p>因此本类<b>不新增唯一索引</b>，只把边界行为与一致性不变量固化为回归测试：</p>
 * <ul>
 *   <li>同名不同内容：都成功，且 {@code doc_count} 与实际存活行数一致；</li>
 *   <li>上传 → 逻辑删除 → 再次上传同名：成功，且已删除历史行与存活行并存；</li>
 *   <li>并发同名上传：无脏数据，{@code doc_count} 不漂移；</li>
 *   <li>并发同内容上传：由唯一索引 {@code uk_kb_alive_file_md5} 兜底去重，最终只保留 1 条存活文档
 *       （同 ID 复用详见 {@code DocumentInstantUploadDedupeTest} 的 TC1～TC4）。</li>
 * </ul>
 *
 * <p><b>事务说明</b>：并发用例需要真实提交才能被其它线程看见，因此本类<b>不使用测试事务</b>
 * （没有类级 {@code @Transactional}），并统一在结束时物理清理测试数据。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest
@AutoConfigureMockMvc
@DisplayName("P1-⑥：kb_document 同名上传与逻辑删除边界")
@org.junit.jupiter.api.Tag("integration")
class DocumentSameNameUploadTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    // ==================================================================
    // 契约：同名存活文档允许存在，且计数一致
    // ==================================================================

    @Test
    @DisplayName("A1：同一知识库内上传同名（不同内容）应都成功，doc_count 与存活行数一致")
    void sameNameUploadWithDifferentContentShouldBeAllowed() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, uniqueName("同名契约"));
        try {
            UploadResult first = upload(token, kbId, "report.txt", "第一版内容");
            UploadResult second = upload(token, kbId, "report.txt", "第二版内容（同名）");

            assertThat(first.code).as("同名首次上传应成功").isZero();
            assertThat(second.code).as("同名再次上传应成功（当前业务口径允许同名存活）").isZero();
            assertThat(second.id).as("两条记录是不同文档").isNotEqualTo(first.id);
            assertThat(aliveDocumentCount(kbId, "report.txt")).as("同名存活行应为 2").isEqualTo(2);
            assertThat(kbDocCount(token, kbId)).as("doc_count 应等于存活行数").isEqualTo(2);
        } finally {
            purge(kbId);
        }
    }

    @Test
    @DisplayName("A2：上传 → 逻辑删除 → 再次上传同名应成功，历史行与存活行并存")
    void deleteThenReuploadSameNameShouldSucceed() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, uniqueName("同名重建"));
        try {
            UploadResult first = upload(token, kbId, "policy.txt", "原始内容");
            assertThat(first.code).isZero();
            assertThat(deleteDocument(token, first.id)).as("逻辑删除应成功").isZero();
            assertThat(kbDocCount(token, kbId)).as("删除后 doc_count 应归零").isZero();

            // 同一文件名 + 同一内容（秒传判定只看存活行，因此应新建一行）
            UploadResult second = upload(token, kbId, "policy.txt", "原始内容");
            assertThat(second.code).as("删除后重建同名文件应成功").isZero();
            assertThat(second.id).as("应是新文档").isNotEqualTo(first.id);

            assertThat(aliveDocumentCount(kbId, "policy.txt")).as("存活行 1 条").isEqualTo(1);
            assertThat(deletedDocumentCount(kbId, "policy.txt")).as("已删除历史行 1 条").isEqualTo(1);
            assertThat(kbDocCount(token, kbId)).as("doc_count 应与存活行一致").isEqualTo(1);
        } finally {
            purge(kbId);
        }
    }

    // ==================================================================
    // 并发边界：无脏数据、计数不漂移
    // ==================================================================

    @Test
    @DisplayName("A3：并发上传同名（内容各异）应全部成功，且 doc_count 与存活行数一致（无脏数据）")
    void concurrentSameNameUploadShouldKeepCountConsistent() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, uniqueName("并发同名"));
        try {
            List<Integer> codes = concurrentUpload(token, kbId, "concurrent.txt", 4, true);
            assertThat(codes).as("同名不同内容应全部成功，codes=%s", codes).allMatch(code -> code == 0);

            int alive = aliveDocumentCount(kbId, "concurrent.txt");
            assertThat(alive).as("4 份不同内容应有 4 条存活行").isEqualTo(4);
            assertThat(kbDocCount(token, kbId)).as("doc_count 必须等于存活行数（无计数漂移）").isEqualTo(alive);
        } finally {
            purge(kbId);
        }
    }

    @Test
    @DisplayName("A4：并发上传同名同内容——唯一索引兜底，最终只保留 1 条存活文档且计数一致")
    void concurrentSameContentUploadShouldStayConsistent() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, uniqueName("并发同内容"));
        try {
            List<Integer> codes = concurrentUpload(token, kbId, "same.txt", 4, false);
            assertThat(codes).as("同内容并发上传都应成功（失败方复用已存在文档），codes=%s", codes)
                    .allMatch(code -> code == 0);

            // 秒传去重原本是"先查后插"，并发下会被击穿；现在由唯一索引 uk_kb_alive_file_md5 兜底，
            // 因此最终必须只剩 1 条存活文档
            int alive = aliveDocumentCount(kbId, "same.txt");
            assertThat(alive).as("并发同内容上传后存活文档必须恰好 1 条").isEqualTo(1);
            assertThat(kbDocCount(token, kbId))
                    .as("doc_count 必须与存活行数一致（无重复计数）")
                    .isEqualTo(1);
            assertThat(chunkCount(kbId)).as("不应产生孤儿切片").isZero();
            System.out.printf("[同名边界] 并发同内容上传 4 次 → 存活行 %d 条（唯一索引兜底去重%s）%n",
                    alive, alive == 1 ? "生效" : "失效（异常）");
        } finally {
            purge(kbId);
        }
    }

    // ==================================================================
    // 测试辅助
    // ==================================================================

    /** 上传结果 */
    private record UploadResult(int code, long id) {
    }

    /**
     * 唯一名称（避免与既有数据冲突）。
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
     * 直传一个文档。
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
        int code = objectMapper.readTree(body).path("code").asInt();
        long id = code == 0 ? objectMapper.readTree(body).path("data").path("id").asLong() : 0L;
        return new UploadResult(code, id);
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
     * 并发上传同名文件。
     *
     * @param token         令牌
     * @param kbId          知识库ID
     * @param fileName      文件名
     * @param threads       线程数
     * @param distinctMd5   是否让各线程内容不同（true=内容各异，false=内容相同）
     * @return 各请求业务码
     * @throws Exception 执行失败
     */
    private List<Integer> concurrentUpload(String token, long kbId, String fileName,
                                           int threads, boolean distinctMd5) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>(threads);
        try {
            for (int i = 0; i < threads; i++) {
                String content = distinctMd5 ? "并发内容-" + i + "-" + System.nanoTime() : "同一份内容";
                futures.add(pool.submit(() -> {
                    start.await();
                    return upload(token, kbId, fileName, content).code();
                }));
            }
            start.countDown();
            List<Integer> codes = new ArrayList<>(threads);
            for (Future<Integer> future : futures) {
                codes.add(future.get(60, TimeUnit.SECONDS));
            }
            return codes;
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 读取知识库详情里的 docCount（知识库没有单条详情接口，走列表接口按 id 匹配）。
     *
     * @param token 令牌
     * @param kbId  知识库ID
     * @return docCount；未在列表中找到时返回 -1
     * @throws Exception 请求失败
     */
    private int kbDocCount(String token, long kbId) throws Exception {
        String body = mockMvc.perform(get("/api/knowledge-bases")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        for (com.fasterxml.jackson.databind.JsonNode node : objectMapper.readTree(body).path("data")) {
            if (node.path("id").asLong() == kbId) {
                return node.path("docCount").asInt();
            }
        }
        return -1;
    }

    private int aliveDocumentCount(long kbId, String fileName) {
        return count("SELECT COUNT(1) FROM kb_document WHERE kb_id = ? AND file_name = ? AND deleted = 0",
                kbId, fileName);
    }

    private int deletedDocumentCount(long kbId, String fileName) {
        return count("SELECT COUNT(1) FROM kb_document WHERE kb_id = ? AND file_name = ? AND deleted = 1",
                kbId, fileName);
    }

    private int chunkCount(long kbId) {
        return count("SELECT COUNT(1) FROM kb_chunk c JOIN kb_document d ON d.id = c.doc_id WHERE d.kb_id = ?", kbId);
    }

    /**
     * 物理清理测试数据（测试库不留残留）。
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
     * 统计计数（绕过 MyBatis-Plus 的逻辑删除过滤）。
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
