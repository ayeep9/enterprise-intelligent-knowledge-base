package com.enterprise.kb.document;

import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.document.service.DocumentParseRecoveryService;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * P1-①「文档状态机崩溃恢复」验收测试（修复后已全部启用）。
 *
 * <p><b>缺陷</b>：解析是"异步任务 + 状态字段"，进程被强杀（容器 kill -9）、OOM、
 * 依赖服务长时间无响应（例如 Milvus 断开导致任务一直挂住）时，任务来不及回写状态，
 * 文档会永久停在 {@code status=1}（解析中）：认领条件 {@code ne(status, PARSING)}
 * 会拒绝一切重新解析（永久 30011），用户只能删除重传。</p>
 *
 * <p><b>修复后的三道防线</b></p>
 * <ol>
 *   <li>任务内异常统一回写：未达上限 → FAILED，达上限 → 死信 DEAD
 *       （{@code DocumentParseRecoveryService#handleFailure}）；</li>
 *   <li>看门狗定时补偿：扫描"更新时间早于阈值且没有运行标记"的解析中文档并推进到终态
 *       （带 Redis 分布式锁，多实例同时只允许一个扫描）；</li>
 *   <li>人工重置接口 {@code POST /api/documents/{id}/parse/reset}：归还重试预算 + 复位状态，
 *       并在未超时且未 force 时拒绝，避免误伤在途任务。</li>
 * </ol>
 *
 * <p><b>复现与验证方式</b>：把文档直接改成"解析中 + 更新时间回拨 30 分钟"
 * （等价于任务被 kill 后遗留的库内状态；阈值配置 {@code kb.parse.recovery.stuck-timeout-minutes=10}），
 * 然后分别走看门狗、重置接口、以及真实异步任务的失败回写路径。</p>
 *
 * <p><b>事务说明</b>：大多数用例处于测试事务中（结束回滚，不污染库）；
 * 两个"真实异步任务"用例必须让数据提交后异步线程才看得到，因此用
 * {@code Propagation.NOT_SUPPORTED} 显式关闭测试事务，并在 finally 里清理数据。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
@DisplayName("P1-①：文档状态机崩溃恢复（PARSING 孤儿必须可恢复）")
@org.junit.jupiter.api.Tag("integration")
class DocumentStateRecoveryTest {

    /** 回拨分钟数：必须大于 kb.parse.recovery.stuck-timeout-minutes（默认 10），否则不构成"卡死" */
    private static final int STUCK_MINUTES = 30;

    /** 等待异步任务落库的最长时间 */
    private static final long ASYNC_TIMEOUT_MS = 20_000L;

    /** 异步轮询间隔 */
    private static final long POLL_INTERVAL_MS = 100L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private KbDocumentMapper documentMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DocumentParseRecoveryService recoveryService;

    // ==================================================================
    // 复现守卫：卡死状态确实会被认领逻辑拒绝（这就是必须补偿的原因）
    // ==================================================================

    @Test
    @DisplayName("复现：崩溃遗留的 PARSING 文档无法直接重新解析（30011），必须靠看门狗/重置恢复")
    void stuckPreconditionIsReproducible() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, "P1状态机-复现");
        long documentId = uploadSimple(token, kbId, "stuck-repro.txt", "状态机复现守卫".getBytes(StandardCharsets.UTF_8));

        forceStuckParsing(documentId, STUCK_MINUTES);

        // 直接重新触发解析仍被"解析中"挡回：这正是孤儿文档卡死的直接原因
        mockMvc.perform(post("/api/documents/" + documentId + "/parse")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(30011));

        // 看门狗可以把它推进到终态（修复点）
        int recovered = recoveryService.recoverStuck();
        assertThat(recovered).as("本轮应至少补偿 1 篇卡死文档").isGreaterThanOrEqualTo(1);
        assertThat(documentMapper.selectById(documentId).getStatus())
                .as("卡死文档应被推进到失败终态（首次尝试，未达上限）")
                .isEqualTo(KbDocument.STATUS_FAILED);
    }

    // ==================================================================
    // A1 + A2：运维/人工重置入口
    // ==================================================================

    @Test
    @DisplayName("A1+A2：超时 PARSING 文档可被重置接口复位，重置后能重新认领（不再 30011）")
    void stuckDocumentShouldBeResettableViaOpsEndpoint() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, "P1状态机-重置");
        long documentId = uploadSimple(token, kbId, "stuck-reset.txt", "重置验收".getBytes(StandardCharsets.UTF_8));
        forceStuckParsing(documentId, STUCK_MINUTES);

        // ① 重置：期望成功
        mockMvc.perform(post("/api/documents/" + documentId + "/parse/reset")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        // ② 状态回到"待解析"，失败原因清空
        KbDocument reset = documentMapper.selectById(documentId);
        assertThat(reset.getStatus()).as("重置后状态应回到待解析（0）").isEqualTo(KbDocument.STATUS_PENDING);
        assertThat(reset.getErrorMsg()).as("重置后失败原因应清空").isNull();

        // ③ 重新认领成功：不再 30011
        mockMvc.perform(post("/api/documents/" + documentId + "/parse")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
    }

    // ==================================================================
    // A3 + A4：阈值保护与强制重置（不误杀在途任务）
    // ==================================================================

    @Test
    @DisplayName("A3：未超过卡死阈值的解析中文档不得被重置（避免误伤正在解析的任务）")
    void resetShouldRefuseParsingDocumentWithinThreshold() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, "P1状态机-阈值");
        long documentId = uploadSimple(token, kbId, "fresh-parsing.txt", "阈值内".getBytes(StandardCharsets.UTF_8));

        // 刚进入解析中（更新时间即当前时间）
        forceStuckParsing(documentId, 0);

        mockMvc.perform(post("/api/documents/" + documentId + "/parse/reset")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(30011));

        assertThat(documentMapper.selectById(documentId).getStatus())
                .as("阈值内的文档状态不应被改动")
                .isEqualTo(KbDocument.STATUS_PARSING);
    }

    @Test
    @DisplayName("A4：force=true 可强制重置（供运维处理未超时但确认已死的文档）")
    void resetShouldSupportForceFlag() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, "P1状态机-强制");
        long documentId = uploadSimple(token, kbId, "force-reset.txt", "强制重置".getBytes(StandardCharsets.UTF_8));
        forceStuckParsing(documentId, 0);

        mockMvc.perform(post("/api/documents/" + documentId + "/parse/reset")
                        .param("force", "true")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        assertThat(documentMapper.selectById(documentId).getStatus())
                .as("强制重置后状态应为待解析")
                .isEqualTo(KbDocument.STATUS_PENDING);
    }

    // ==================================================================
    // A7：权限校验（复用既有鉴权体系，不新增独立鉴权逻辑）
    // ==================================================================

    @Test
    @DisplayName("A7：viewer（无 doc:parse）调用重置接口应返回 20002")
    void resetShouldRequireDocParsePermission() throws Exception {
        String adminToken = login("admin", "123456");
        String viewerToken = login("viewer", "123456");
        long kbId = createKnowledgeBase(adminToken, "P1状态机-权限");
        long documentId = uploadSimple(adminToken, kbId, "perm-reset.txt", "权限校验".getBytes(StandardCharsets.UTF_8));
        forceStuckParsing(documentId, STUCK_MINUTES);

        mockMvc.perform(post("/api/documents/" + documentId + "/parse/reset")
                        .header("Authorization", "Bearer " + viewerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20002));

        assertThat(documentMapper.selectById(documentId).getStatus())
                .as("无权用户不得改动文档状态")
                .isEqualTo(KbDocument.STATUS_PARSING);
    }

    // ==================================================================
    // A5 + A6：看门狗自动补偿
    // ==================================================================

    @Test
    @DisplayName("A5：看门狗应把超时 PARSING 文档推进到终态，且不动未超时文档")
    void watchdogShouldRecoverStuckDocumentAutomatically() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, "P1状态机-看门狗");

        long stuckId = uploadSimple(token, kbId, "watchdog-stuck.txt", "超时文档".getBytes(StandardCharsets.UTF_8));
        long freshId = uploadSimple(token, kbId, "watchdog-fresh.txt", "未超时文档".getBytes(StandardCharsets.UTF_8));
        forceStuckParsing(stuckId, STUCK_MINUTES);
        forceStuckParsing(freshId, 0);

        int recovered = recoveryService.recoverStuck();

        assertThat(recovered).as("至少应补偿超时的那一篇").isGreaterThanOrEqualTo(1);
        assertThat(documentMapper.selectById(stuckId).getStatus())
                .as("超过卡死阈值的文档应被推进到失败终态")
                .isEqualTo(KbDocument.STATUS_FAILED);
        assertThat(documentMapper.selectById(stuckId).getErrorMsg())
                .as("补偿必须写明原因，便于用户/运维判断")
                .contains("看门狗");
        assertThat(documentMapper.selectById(freshId).getStatus())
                .as("未超过阈值的文档不得被看门狗改动")
                .isEqualTo(KbDocument.STATUS_PARSING);
    }

    @Test
    @DisplayName("边界校验：有运行标记的在途任务，即使更新很久也不得被看门狗终止")
    void watchdogShouldNotKillRunningDocument() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, "P1状态机-边界");
        long documentId = uploadSimple(token, kbId, "running-long.txt", "长任务".getBytes(StandardCharsets.UTF_8));

        // 模拟"任务仍在运行"：写入运行标记（真实链路里由 triggerParse 认领成功后写入）
        recoveryService.beginAttempt(documentId);
        // 同时把更新时间回拨到阈值之外：说明"仅凭超时"会误判，必须叠加运行标记判断
        forceStuckParsing(documentId, STUCK_MINUTES);

        recoveryService.recoverStuck();
        assertThat(documentMapper.selectById(documentId).getStatus())
                .as("在途任务不得被看门狗终止")
                .isEqualTo(KbDocument.STATUS_PARSING);

        // 任务真正结束（标记被清）之后，看门狗才应该接手
        recoveryService.clearRunningMarker(documentId);
        recoveryService.recoverStuck();
        assertThat(documentMapper.selectById(documentId).getStatus())
                .as("任务结束后残留的解析中状态应被补偿")
                .isEqualTo(KbDocument.STATUS_FAILED);
    }

    // ==================================================================
    // 死信：达到最大尝试次数
    // ==================================================================

    @Test
    @DisplayName("死信：尝试次数达到上限的卡死文档应进入死信状态，并提示人工重置")
    void stuckDocumentShouldEnterDeadLetterAfterMaxAttempts() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, "P1状态机-死信");
        long documentId = uploadSimple(token, kbId, "dead-letter.txt", "死信验收".getBytes(StandardCharsets.UTF_8));

        // 模拟已经失败/崩溃过若干次：每次 beginAttempt 都会让尝试计数 +1（共 3 次，达到默认上限）
        for (int i = 0; i < 3; i++) {
            recoveryService.beginAttempt(documentId);
        }
        recoveryService.clearRunningMarker(documentId);
        forceStuckParsing(documentId, STUCK_MINUTES);

        recoveryService.recoverStuck();

        KbDocument dead = documentMapper.selectById(documentId);
        assertThat(dead.getStatus()).as("达到最大尝试次数应进入死信（4）").isEqualTo(KbDocument.STATUS_DEAD);
        assertThat(dead.getErrorMsg()).as("死信原因应包含人工重置指引").contains("重置重试");

        // 重置接口必须能救回死信文档：状态复位 + 重试预算归还
        mockMvc.perform(post("/api/documents/" + documentId + "/parse/reset")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
        assertThat(documentMapper.selectById(documentId).getStatus()).isEqualTo(KbDocument.STATUS_PENDING);
        mockMvc.perform(post("/api/documents/" + documentId + "/parse")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
    }

    // ==================================================================
    // 场景：容器被 kill / 依赖（如 Milvus）长时间无响应
    // ==================================================================

    @Test
    @DisplayName("场景：容器 kill -9（任务无任何回写）遗留的孤立文档应被自动标记失败，并可重置重试")
    void killedOrBlockedTaskShouldBeRecoveredAndRetriable() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, "P1状态机-容器kill");
        long documentId = uploadSimple(token, kbId, "killed.txt", "容器kill场景".getBytes(StandardCharsets.UTF_8));

        // kill -9 的库内签名：状态停在解析中、更新时间停在死亡时刻、没有任何运行标记
        forceStuckParsing(documentId, STUCK_MINUTES);
        recoveryService.clearRunningMarker(documentId);

        // ① 看门狗自动标记失败（无需人工介入）
        recoveryService.recoverStuck();
        KbDocument failed = documentMapper.selectById(documentId);
        assertThat(failed.getStatus()).isEqualTo(KbDocument.STATUS_FAILED);
        assertThat(failed.getErrorMsg()).contains("看门狗");

        // ② 重置接口生效，文档恢复可用
        mockMvc.perform(post("/api/documents/" + documentId + "/parse/reset")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
        assertThat(documentMapper.selectById(documentId).getStatus()).isEqualTo(KbDocument.STATUS_PENDING);

        // ③ 重新解析能被正常受理（不再 30011）
        mockMvc.perform(post("/api/documents/" + documentId + "/parse")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
        // 注：Milvus 断开与容器 kill 对"文档状态机"留下的签名完全一致（解析中 + 无任务持有者），
        // 补偿机制与失败原因无关，因此同一用例覆盖这两类场景。
    }

    // ==================================================================
    // 端到端（真实异步线程，测试事务关闭）
    // ==================================================================

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @DisplayName("端到端：解析任务内部异常必须自动回写为失败（不再是永久解析中）")
    void parseFailureShouldBeWrittenBackByWorker() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, "P1状态机-回写");
        // 空白内容 → 解析器判定"未提取到文本" → 任务内 BusinessException
        long documentId = uploadSimple(token, kbId, "blank.txt", "   \n\t  ".getBytes(StandardCharsets.UTF_8));
        try {
            mockMvc.perform(post("/api/documents/" + documentId + "/parse")
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0));

            KbDocument document = awaitStatus(documentId, KbDocument.STATUS_FAILED);
            assertThat(document.getErrorMsg())
                    .as("失败原因必须落库，前端轮询能看到")
                    .contains("未提取到文本");
        } finally {
            cleanup(token, kbId, documentId);
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @DisplayName("端到端：连续失败达到上限后进入死信，重置后可再次解析")
    void repeatedFailureShouldEnterDeadLetter() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKnowledgeBase(token, "P1状态机-连续失败");
        long documentId = uploadSimple(token, kbId, "blank-repeat.txt", "   \n\t  ".getBytes(StandardCharsets.UTF_8));
        try {
            KbDocument latest = null;
            for (int attempt = 0; attempt < 3; attempt++) {
                mockMvc.perform(post("/api/documents/" + documentId + "/parse")
                                .header("Authorization", "Bearer " + token))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.code").value(0));
                latest = awaitTerminalParseFailure(documentId);
                if (latest.getStatus() == KbDocument.STATUS_DEAD) {
                    break;
                }
            }
            assertThat(latest).isNotNull();
            assertThat(latest.getStatus())
                    .as("第 3 次失败后应进入死信（默认 kb.parse.recovery.max-attempts=3）")
                    .isEqualTo(KbDocument.STATUS_DEAD);
            assertThat(latest.getErrorMsg()).contains("重置重试");

            // 死信文档经人工重置后可再次解析
            mockMvc.perform(post("/api/documents/" + documentId + "/parse/reset")
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0));
            mockMvc.perform(post("/api/documents/" + documentId + "/parse")
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0));
        } finally {
            cleanup(token, kbId, documentId);
        }
    }

    // ==================================================================
    // 测试辅助
    // ==================================================================

    /**
     * 等待文档进入指定状态。
     *
     * @param documentId 文档ID
     * @param expected   期望状态
     * @return 命中的文档
     * @throws InterruptedException 等待被中断
     */
    private KbDocument awaitStatus(long documentId, int expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + ASYNC_TIMEOUT_MS;
        KbDocument document = null;
        while (System.currentTimeMillis() < deadline) {
            document = documentMapper.selectById(documentId);
            if (document != null && document.getStatus() != null && document.getStatus() == expected) {
                return document;
            }
            Thread.sleep(POLL_INTERVAL_MS);
        }
        throw new AssertionError("等待状态超时：期望 " + expected + "，实际 "
                + (document == null ? "文档不存在" : document.getStatus()));
    }

    /**
     * 等待解析进入失败终态（FAILED 或死信 DEAD）。
     *
     * @param documentId 文档ID
     * @return 处于失败终态的文档
     * @throws InterruptedException 等待被中断
     */
    private KbDocument awaitTerminalParseFailure(long documentId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + ASYNC_TIMEOUT_MS;
        KbDocument document = null;
        while (System.currentTimeMillis() < deadline) {
            document = documentMapper.selectById(documentId);
            if (document != null && document.getStatus() != null
                    && (document.getStatus() == KbDocument.STATUS_FAILED
                    || document.getStatus() == KbDocument.STATUS_DEAD)) {
                return document;
            }
            Thread.sleep(POLL_INTERVAL_MS);
        }
        throw new AssertionError("等待解析失败终态超时，实际状态="
                + (document == null ? "文档不存在" : document.getStatus()));
    }

    /**
     * 清理非事务用例产生的数据（删除知识库会级联清理文档与切片）与 Redis 运行态。
     *
     * @param token      令牌
     * @param kbId       知识库ID
     * @param documentId 文档ID
     */
    private void cleanup(String token, long kbId, long documentId) {
        try {
            recoveryService.resetRuntimeState(documentId);
        } catch (Exception ignored) {
            // 清理失败不影响断言结论
        }
        try {
            mockMvc.perform(delete("/api/knowledge-bases/" + kbId)
                    .header("Authorization", "Bearer " + token));
        } catch (Exception ignored) {
            // 同上
        }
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
     * 创建知识库并返回 ID（名称带纳秒后缀，避免同一 owner 下重名冲突）。
     *
     * @param token  令牌
     * @param prefix 名称前缀
     * @return 知识库ID
     * @throws Exception 请求失败
     */
    private long createKnowledgeBase(String token, String prefix) throws Exception {
        String name = prefix + "-" + System.nanoTime();
        String body = mockMvc.perform(post("/api/knowledge-bases")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\",\"description\":\"P1验收\",\"visibility\":0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data").path("id").asLong();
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
     * 制造"崩溃遗留的解析中"状态：直接把状态改成解析中并把更新时间回拨。
     *
     * <p>用 JDBC 是为了绕开实体填充与逻辑删除条件，精确模拟进程被强杀后的库内状态。</p>
     *
     * @param documentId 文档ID
     * @param minutesAgo 回拨分钟数；0 表示"刚刚进入解析中"
     */
    private void forceStuckParsing(long documentId, int minutesAgo) {
        jdbcTemplate.update(
                "UPDATE kb_document SET status = ?, update_time = DATE_SUB(NOW(), INTERVAL ? MINUTE) WHERE id = ?",
                KbDocument.STATUS_PARSING, minutesAgo, documentId);
    }

    /**
     * 读取底层状态（忽略逻辑删除条件），用于断言。
     *
     * @param documentId 文档ID
     * @return 状态值
     */
    private int rawStatus(long documentId) {
        Integer status = jdbcTemplate.queryForObject(
                "SELECT status FROM kb_document WHERE id = ?", Integer.class, documentId);
        return status == null ? -1 : status;
    }
}
