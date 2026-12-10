package com.enterprise.kb.document;

import com.enterprise.kb.common.event.DocumentChunksChangedEvent;
import com.enterprise.kb.document.chunk.TextChunk;
import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.document.service.DocumentParsePersistence;
import com.enterprise.kb.vector.store.VectorStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * P1-③「删除与解析任务竞态」复现与验收测试骨架。
 *
 * <p><b>本类只定义契约，不含任何业务修复代码</b>；修复实现位于
 * {@code DocumentParsePersistence#replaceChunksAndMarkSuccess}（落库前重新校验文档存活）。</p>
 *
 * <p><b>缺陷现象</b>：文档正在解析时被删除，随后解析落库会在 {@code kb_chunk} 中留下
 * 已删除文档的<b>孤儿切片</b>，并进一步触发向量模块为孤儿切片建索引。</p>
 *
 * <p><b>根因（已定位）</b>：{@code DocumentParseWorker} 在第 76 行读出文档快照，第 90 行落库时
 * 直接使用该快照，事务内<b>没有重新校验文档是否仍存在/未被删除</b>；而
 * {@code replaceChunksAndMarkSuccess} 是"先插切片、再更新文档"，逻辑删除条件只拦住状态更新，
 * 拦不住切片插入。</p>
 *
 * <p><b>复现步骤</b>（详见 docs/p1/p1-03-delete-parse-race.md，等价的确定性序列）</p>
 * <ol>
 *   <li>上传文档，拿到 documentId；</li>
 *   <li>读出快照 {@code KbDocument snapshot = documentMapper.selectById(documentId)}（模拟 worker 第 76 行）；</li>
 *   <li>{@code DELETE /api/documents/{id}} → code=0；</li>
 *   <li>调用 {@code parsePersistence.replaceChunksAndMarkSuccess(snapshot, chunks)}（模拟 worker 第 90 行）；</li>
 *   <li>统计 {@code SELECT COUNT(1) FROM kb_chunk WHERE doc_id = ?}：修复前 &gt; 0（孤儿），修复后 = 0。</li>
 * </ol>
 *
 * <p><b>当前状态</b>：2 个用例为红（A1/A2）、1 个为红但标注 {@link Disabled}（需要并发/事件观测），
 * 其余 3 个是"先行守卫"（当前应为绿，用于防止修复过程破坏既有正确行为）。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
@RecordApplicationEvents
@DisplayName("P1-③：删除与解析任务竞态（不得留下孤儿切片）")
@org.junit.jupiter.api.Tag("integration")
class DeleteParseRaceTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private KbDocumentMapper documentMapper;

    @Autowired
    private DocumentParsePersistence parsePersistence;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    /** 向量库：用于断言竞态期间没有为孤儿切片写入向量 */
    @Autowired
    private VectorStore vectorStore;

    // ==================================================================
    // A1 + A3：删除后落库不得插入切片
    // ==================================================================

    @Test
    @DisplayName("A1+A3：删除后解析任务落库时不得插入孤儿切片（事务内需重新校验文档存活）")
    void persistAfterDeleteShouldNotInsertOrphanChunks() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, "P1竞态-A1");
        long documentId = uploadSimple(token, kbId, "race-a1.txt", "竞态验收".getBytes(StandardCharsets.UTF_8));

        // ① 模拟解析任务开始时读到的快照（worker 第 76 行）
        KbDocument snapshot = documentMapper.selectById(documentId);
        assertThat(snapshot).as("前置：文档应存在").isNotNull();

        // ② 文档在解析落库之前被删除
        mockMvc.perform(delete("/api/documents/" + documentId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        // ③ 在途解析继续落库（worker 第 90 行）
        parsePersistence.replaceChunksAndMarkSuccess(snapshot, sampleChunks());

        // ④ 关键断言：不得留下任何切片
        assertThat(chunkCount(documentId))
                .as("文档已删除，落库必须放弃：kb_chunk 中不得出现该文档的切片（当前缺陷点）")
                .isZero();
    }

    // ==================================================================
    // A2：放弃落库需有明确返回值/日志
    // ==================================================================

    @Test
    @DisplayName("A2：文档已删除时落库应报告 0 条（明确“未落库”，便于日志与调用方判断）")
    void persistAfterDeleteShouldReportNothingPersisted() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, "P1竞态-A2");
        long documentId = uploadSimple(token, kbId, "race-a2.txt", "返回值契约".getBytes(StandardCharsets.UTF_8));

        KbDocument snapshot = documentMapper.selectById(documentId);
        mockMvc.perform(delete("/api/documents/" + documentId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));

        int persisted = parsePersistence.replaceChunksAndMarkSuccess(snapshot, sampleChunks());

        assertThat(persisted)
                .as("文档已删除：返回值必须为 0（当前返回切片数，缺陷点）")
                .isZero();
        assertThat(chunkCount(documentId)).isZero();
    }

    // ==================================================================
    // A4：先行守卫——已删除文档不得被落库复活
    // ==================================================================

    @Test
    @DisplayName("守卫：落库不得把已逻辑删除的文档状态改回“解析成功”")
    void persistAfterDeleteMustNotResurrectDeletedDocument() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, "P1竞态-A4");
        long documentId = uploadSimple(token, kbId, "race-a4.txt", "状态不复活".getBytes(StandardCharsets.UTF_8));

        KbDocument snapshot = documentMapper.selectById(documentId);
        mockMvc.perform(delete("/api/documents/" + documentId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));

        parsePersistence.replaceChunksAndMarkSuccess(snapshot, sampleChunks());

        assertThat(documentMapper.selectById(documentId)).as("逻辑删除的文档不得重新可查").isNull();
        assertThat(rawStatus(documentId))
                .as("底层 status 不得被改成 2（解析成功）")
                .isNotEqualTo(KbDocument.STATUS_SUCCESS);
    }

    // ==================================================================
    // A6：先行守卫——反向顺序（解析先落库、删除后到）
    // ==================================================================

    @Test
    @DisplayName("守卫：解析已落库后再删除，必须把切片清理干净")
    void deleteShouldCleanChunksInsertedByInFlightParse() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, "P1竞态-A6");
        long documentId = uploadSimple(token, kbId, "race-a6.txt", "先落库后删除".getBytes(StandardCharsets.UTF_8));

        KbDocument snapshot = documentMapper.selectById(documentId);
        parsePersistence.replaceChunksAndMarkSuccess(snapshot, sampleChunks());
        assertThat(chunkCount(documentId)).as("前置：解析已落库").isPositive();

        mockMvc.perform(delete("/api/documents/" + documentId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        assertThat(chunkCount(documentId)).as("删除必须清理已落库切片").isZero();
    }

    // ==================================================================
    // A7：先行守卫——删除后再解析返回 30003
    // ==================================================================

    @Test
    @DisplayName("守卫：已删除文档触发解析应返回 30003（既有行为不得回退）")
    void parseOfDeletedDocumentShouldBeRejectedWithDocNotFound() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, "P1竞态-A7");
        long documentId = uploadSimple(token, kbId, "race-a7.txt", "删除后解析".getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(delete("/api/documents/" + documentId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));

        mockMvc.perform(post("/api/documents/" + documentId + "/parse")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(30003));
    }

    // ==================================================================
    // A8 + B4：真实并发（解析异步执行 + 删除同时发起）
    // ==================================================================

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @DisplayName("A8+B4：多轮并发“删除 + 触发解析”后不得存在任何孤儿切片，且不产生向量写入")
    void concurrentDeleteAndParseShouldLeaveNoOrphanChunks() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, "P1竞态-A8");
        long vectorCountBefore = vectorStore.count();
        int rounds = 10;
        int deleted = 0;
        try {
            for (int round = 1; round <= rounds; round++) {
                // 用较大正文让解析耗时更长，从而与删除请求真正重叠
                StringBuilder text = new StringBuilder();
                for (int i = 0; i < 800; i++) {
                    text.append("第").append(i).append("段：年假需提前三个工作日申请，病假需提供医院证明。\n");
                }
                long documentId = uploadSimple(token, kbId, "race-a8-" + round + ".txt",
                        text.toString().getBytes(StandardCharsets.UTF_8));

                // 先提交解析（异步线程池执行），紧接着删除同一篇文档 → 形成"删除 vs 在途解析"竞态
                mockMvc.perform(post("/api/documents/" + documentId + "/parse")
                        .header("Authorization", "Bearer " + token));
                String deleteBody = mockMvc.perform(delete("/api/documents/" + documentId)
                                .header("Authorization", "Bearer " + token))
                        .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
                if (objectMapper.readTree(deleteBody).path("code").asInt() == 0) {
                    deleted++;
                }
            }
            // 给在途解析任务留出落库时间：若修复无效，这一步之后必然出现孤儿切片
            Thread.sleep(3000);

            assertThat(deleted).as("删除请求应全部成功（删除主流程不被解析任务干扰）").isEqualTo(rounds);
            assertThat(orphanChunkCount())
                    .as("全库不得存在“文档已删除但切片仍在”的孤儿切片")
                    .isZero();
            assertThat(vectorStore.count())
                    .as("竞态期间不得为任何切片写入向量（向量数保持不变）")
                    .isEqualTo(vectorCountBefore);
        } finally {
            mockMvc.perform(delete("/api/knowledge-bases/" + kbId)
                    .header("Authorization", "Bearer " + token));
        }
    }

    // ==================================================================
    // A5：放弃落库不得触发下游动作（事件观测）
    // ==================================================================

    @Test
    @DisplayName("A5：放弃落库时不得发布 DocumentChunksChangedEvent(REPLACED)，避免为孤儿切片建向量")
    void abandonedPersistShouldNotPublishChunksChangedEvent(ApplicationEvents events) throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, "P1竞态-A5");
        long documentId = uploadSimple(token, kbId, "race-a5.txt", "事件观测".getBytes(StandardCharsets.UTF_8));
        KbDocument snapshot = documentMapper.selectById(documentId);

        // 文档先被删除，再模拟"在途解析"继续落库
        mockMvc.perform(delete("/api/documents/" + documentId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));
        int persisted = parsePersistence.replaceChunksAndMarkSuccess(snapshot, sampleChunks());

        assertThat(persisted).as("文档已删除：应放弃落库并返回 0").isZero();
        assertThat(chunkCount(documentId)).as("不得写入任何切片").isZero();
        assertThat(events.stream(DocumentChunksChangedEvent.class)
                .filter(event -> event.documentId() == documentId)
                .filter(event -> event.type() == DocumentChunksChangedEvent.ChangeType.REPLACED)
                .count())
                .as("不得发布 REPLACED 事件（否则向量模块会为孤儿切片建索引）")
                .isZero();
    }

    // ==================================================================
    // 测试辅助
    // ==================================================================

    /**
     * 构造两段示例切片（内容长度与 charStart/charEnd 保持一致，符合 TextChunk 的取值约定）。
     *
     * @return 切片列表
     */
    private List<TextChunk> sampleChunks() {
        return List.of(
                new TextChunk(0, "第一段：年假需提前三个工作日申请。", 0, 17, 12),
                new TextChunk(1, "第二段：病假需提供医院证明。", 17, 31, 11));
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
     * 创建知识库并返回 ID。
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
                        .content("{\"name\":\"" + name + "-" + System.nanoTime()
                                + "\",\"description\":\"P1验收\",\"visibility\":0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data").path("id").asLong();
    }

    /**
     * 全库孤儿切片计数：文档已逻辑删除（或不存在）但切片仍在记为孤儿。
     *
     * @return 孤儿切片数量
     */
    private int orphanChunkCount() {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM kb_chunk c LEFT JOIN kb_document d "
                        + "ON d.id = c.doc_id AND d.deleted = 0 WHERE d.id IS NULL", Integer.class);
        return count == null ? 0 : count;
    }

    /**
     * 直传文档并返回文档ID。
     *
     * @param token 令牌
     * @param kbId  知识库ID
     * @param name  文件名
     * @param bytes 内容
     * @return 文档ID
     * @throws Exception 请求失败
     */
    private long uploadSimple(String token, long kbId, String name, byte[] bytes) throws Exception {
        String body = mockMvc.perform(multipart("/api/documents/upload/simple")
                        .file(new MockMultipartFile("file", name, "text/plain", bytes))
                        .param("kbId", String.valueOf(kbId))
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data").path("id").asLong();
    }

    /**
     * 统计某文档的切片数量（切片是物理删除，用 SQL 计数最可靠）。
     *
     * @param documentId 文档ID
     * @return 切片数量
     */
    private int chunkCount(long documentId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM kb_chunk WHERE doc_id = ?", Integer.class, documentId);
        return count == null ? 0 : count;
    }

    /**
     * 忽略逻辑删除标记，直接读底层 status（用于验证"状态不得被落库复活"）。
     *
     * @param documentId 文档ID
     * @return status 原始值
     */
    private int rawStatus(long documentId) {
        Integer status = jdbcTemplate.queryForObject(
                "SELECT status FROM kb_document WHERE id = ?", Integer.class, documentId);
        return status == null ? -1 : status;
    }
}
