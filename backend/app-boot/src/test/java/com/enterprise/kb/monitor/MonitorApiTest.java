package com.enterprise.kb.monitor;

import com.enterprise.kb.monitor.support.MonitorStatCache;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P2-18】监控看板接口集成测试。
 *
 * <p>覆盖四件事：<b>权限（仅管理员）</b>、<b>总览数值与缓存行为（命中/失效重算）</b>、
 * <b>解析/死信统计的时间范围筛选与数据库真实数据一致</b>、<b>健康探测四组件</b>。</p>
 *
 * <p><b>为什么统计用例使用"历史固定时间窗"</b>：解析/死信统计是按时间范围筛选的，
 * 若用"最近 N 小时"就会把其它测试类留下的数据一起算进来，断言必然脆弱。
 * 这里选择 2026-01 与 2026-03 这类<b>不可能有真实数据</b>的历史窗口，
 * 只插入本用例的 fixture，从而做到逐字段精确断言。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.monitor.cache-enabled=true",
        "kb.monitor.cache-ttl-seconds=300"
})
@AutoConfigureMockMvc
@DisplayName("P2-18：监控看板接口")
@org.junit.jupiter.api.Tag("integration")
class MonitorApiTest {

    /** 解析统计固定窗口（范围内） */
    private static final String PARSE_WINDOW_START = "2026-01-01 00:00:00";
    private static final String PARSE_WINDOW_END = "2026-01-01 23:59:59";

    /** 死信统计固定窗口（范围内） */
    private static final String DL_WINDOW_START = "2026-03-01 00:00:00";
    private static final String DL_WINDOW_END = "2026-03-01 23:59:59";

    /** fixture 主键基址（与真实雪花ID区分，便于清理） */
    private static final long FIXTURE_ID_BASE = 991_000_000_000_000_000L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private MonitorStatCache monitorStatCache;

    /** 本用例创建的知识库ID */
    private final List<Long> createdKbIds = new ArrayList<>();

    /** 本用例插入的解析任务ID */
    private final List<Long> createdTaskIds = new ArrayList<>();

    /** 本用例插入的死信ID */
    private final List<Long> createdDlIds = new ArrayList<>();

    @BeforeEach
    void clearMonitorCache() {
        clearCacheKeys();
    }

    @AfterEach
    void cleanUp() {
        for (Long id : createdTaskIds) {
            jdbcTemplate.update("DELETE FROM kb_document_parse_task WHERE id = ?", id);
        }
        for (Long id : createdDlIds) {
            jdbcTemplate.update("DELETE FROM kb_vector_delete_dl WHERE id = ?", id);
        }
        for (Long kbId : createdKbIds) {
            jdbcTemplate.update("DELETE FROM kb_member WHERE kb_id = ?", kbId);
            jdbcTemplate.update("DELETE FROM kb_document WHERE kb_id = ?", kbId);
            jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id = ?", kbId);
        }
        createdTaskIds.clear();
        createdDlIds.clear();
        createdKbIds.clear();
        clearCacheKeys();
    }

    // ==================================================================
    // TC-M13：权限（仅管理员）
    // ==================================================================

    @Test
    @DisplayName("TC-M13：只读账号访问四个监控接口均返回 20002，管理员正常返回")
    void monitorEndpointsShouldRequireAdminPermission() throws Exception {
        String viewer = login("viewer", "123456");
        for (String path : List.of("/api/monitor/overview", "/api/monitor/parse-stat",
                "/api/monitor/dl-stat", "/api/monitor/health-check")) {
            mockMvc.perform(get(path).header("Authorization", "Bearer " + viewer))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(20002));
        }

        String admin = login("admin", "123456");
        for (String path : List.of("/api/monitor/overview", "/api/monitor/parse-stat",
                "/api/monitor/dl-stat", "/api/monitor/health-check")) {
            mockMvc.perform(get(path).header("Authorization", "Bearer " + admin))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0));
        }
    }

    // ==================================================================
    // TC-M14：总览 + 缓存命中 / 失效重算
    // ==================================================================

    @Test
    @DisplayName("TC-M14：总览返回五组指标；5 分钟缓存生效，缓存被清理后自动重算并反映新增数据")
    void overviewShouldCacheAndRecomputeWhenEvicted() throws Exception {
        String admin = login("admin", "123456");

        // 1) 首次调用：实时统计
        JsonNode first = callJson(admin, "/api/monitor/overview");
        assertThat(first.path("data").path("meta").path("fromCache").asBoolean()).isFalse();
        assertThat(first.path("data").path("meta").path("stale").asBoolean()).isFalse();
        assertThat(first.path("data").path("meta").path("cacheKey").asText()).isEqualTo("kb:monitor:cache:overview");
        JsonNode overview = first.path("data").path("data");
        for (String section : List.of("knowledgeBase", "parseTask", "vectorDeadLetter",
                "countInspect", "audit", "micrometer")) {
            assertThat(overview.has(section)).as("总览应包含分组 %s", section).isTrue();
        }
        long kbTotalBefore = overview.path("knowledgeBase").path("total").asLong();

        // 缓存确实写进了 Redis，且 TTL 不超过 5 分钟
        Long ttl = redisTemplate.getExpire("kb:monitor:cache:overview");
        assertThat(ttl).as("统计结果应带 5 分钟 TTL").isNotNull().isBetween(1L, 300L);
        assertThat(redisTemplate.hasKey("kb:monitor:last:overview"))
                .as("同时应写入降级用缓存").isTrue();

        // 2) 新增一个知识库后再次调用：仍命中缓存 → 数值不变（证明缓存生效、没有每次查库）
        long kbId = createKnowledgeBase(admin, "MONITOR-P2-18-" + System.nanoTime());
        JsonNode cached = callJson(admin, "/api/monitor/overview");
        assertThat(cached.path("data").path("meta").path("fromCache").asBoolean())
                .as("5 分钟内应命中缓存").isTrue();
        assertThat(cached.path("data").path("data").path("knowledgeBase").path("total").asLong())
                .as("缓存命中时数字应与首次一致（不是实时值）")
                .isEqualTo(kbTotalBefore);

        // 3) 模拟缓存过期：删除缓存后重新调用 → 自动重算，反映新增知识库
        clearCacheKeys();
        JsonNode recomputed = callJson(admin, "/api/monitor/overview");
        assertThat(recomputed.path("data").path("meta").path("fromCache").asBoolean()).isFalse();
        long kbTotalAfter = recomputed.path("data").path("data").path("knowledgeBase").path("total").asLong();
        assertThat(kbTotalAfter)
                .as("缓存失效后应重算并反映新增数据（%s → %s）", kbTotalBefore, kbTotalAfter)
                .isEqualTo(kbTotalBefore + 1);
        assertThat(recomputed.path("data").path("data").path("knowledgeBase").path("createdLast24h").asLong())
                .as("新增知识库应计入 24h 新增").isGreaterThanOrEqualTo(1L);
    }

    @Test
    @DisplayName("TC-M14：总览数值与数据库真实数据一致（存活文档真值 vs 计数列之和）")
    void overviewNumbersShouldMatchDatabase() throws Exception {
        String admin = login("admin", "123456");
        long kbId = createKnowledgeBase(admin, "MONITOR-P2-18-DB-" + System.nanoTime());
        long aliveTotal = queryLong("SELECT COUNT(*) FROM kb_document WHERE deleted = 0");

        JsonNode data = callJson(admin, "/api/monitor/overview").path("data").path("data");
        assertThat(data.path("knowledgeBase").path("documentAliveTotal").asLong())
                .as("存活文档真值应与数据库一致")
                .isEqualTo(aliveTotal);
        assertThat(data.path("knowledgeBase").path("total").asLong())
                .as("存活知识库数应与数据库一致")
                .isEqualTo(queryLong("SELECT COUNT(*) FROM kb_knowledge_base WHERE deleted = 0"));
        assertThat(data.path("knowledgeBase").path("enabled").asLong())
                .isEqualTo(queryLong("SELECT COUNT(*) FROM kb_knowledge_base WHERE deleted = 0 AND status = 1"));
        assertThat(data.path("audit").path("operationTotal24h").asLong())
                .as("24h 操作总量应与审计表一致")
                .isEqualTo(queryLong("SELECT COUNT(*) FROM sys_operation_audit_log "
                        + "WHERE operate_time >= DATE_SUB(NOW(), INTERVAL 24 HOUR)"));
        assertThat(data.path("unavailableSections").isArray()).isTrue();
    }

    // ==================================================================
    // TC-M15：解析统计（时间范围筛选 + 口径）
    // ==================================================================

    @Test
    @DisplayName("TC-M15：解析统计按时间范围筛选，范围内外的任务区分正确且口径与数据库一致")
    void parseStatShouldRespectTimeRange() throws Exception {
        String admin = login("admin", "123456");

        // 范围内：成功 1 条（耗时 1000ms）
        insertParseTask(FIXTURE_ID_BASE + 1, FIXTURE_ID_BASE + 101, 2, 0, 1000L,
                LocalDateTime.of(2026, 1, 1, 10, 0, 0));
        // 范围内：死信 1 条（重试 3 次、耗时 500ms）
        insertParseTask(FIXTURE_ID_BASE + 2, FIXTURE_ID_BASE + 102, 5, 3, 500L,
                LocalDateTime.of(2026, 1, 1, 11, 0, 0));
        // 范围外：成功 1 条（不应被计入）
        insertParseTask(FIXTURE_ID_BASE + 3, FIXTURE_ID_BASE + 103, 2, 0, 900L,
                LocalDateTime.of(2026, 2, 1, 10, 0, 0));

        JsonNode body = callJson(admin, "/api/monitor/parse-stat",
                "startTime", PARSE_WINDOW_START, "endTime", PARSE_WINDOW_END);
        assertThat(body.path("data").path("meta").path("fromCache").asBoolean()).isFalse();
        JsonNode stat = body.path("data").path("data");

        assertThat(stat.path("total").asLong()).as("范围内共 2 条任务").isEqualTo(2L);
        assertThat(stat.path("success").asLong()).isEqualTo(1L);
        assertThat(stat.path("dead").asLong()).isEqualTo(1L);
        assertThat(stat.path("retryableFailed").asLong()).isZero();
        assertThat(stat.path("timeout").asLong()).isZero();
        assertThat(stat.path("queued").asLong()).isZero();
        assertThat(stat.path("running").asLong()).isZero();
        assertThat(stat.path("terminalTotal").asLong()).isEqualTo(2L);
        assertThat(stat.path("successRate").asDouble()).as("1/2").isEqualTo(0.5D);
        assertThat(stat.path("failureRate").asDouble()).isEqualTo(0.5D);
        assertThat(stat.path("avgDurationMs").asLong()).as("(1000+500)/2").isEqualTo(750L);
        assertThat(stat.path("maxDurationMs").asLong()).isEqualTo(1000L);
        assertThat(stat.path("retryCountTotal").asLong()).as("死信那条重试 3 次").isEqualTo(3L);

        // 与数据库直查口径一致
        assertThat(stat.path("total").asLong()).isEqualTo(queryLong(
                "SELECT COUNT(*) FROM kb_document_parse_task WHERE create_time BETWEEN ? AND ?",
                LocalDateTime.of(2026, 1, 1, 0, 0, 0), LocalDateTime.of(2026, 1, 1, 23, 59, 59)));

        // 缓存按范围分桶：同一范围第二次命中缓存
        JsonNode second = callJson(admin, "/api/monitor/parse-stat",
                "startTime", PARSE_WINDOW_START, "endTime", PARSE_WINDOW_END);
        assertThat(second.path("data").path("meta").path("fromCache").asBoolean()).isTrue();

        // 起始晚于结束 → 参数错误
        mockMvc.perform(get("/api/monitor/parse-stat")
                        .param("startTime", PARSE_WINDOW_END).param("endTime", PARSE_WINDOW_START)
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001));
    }

    // ==================================================================
    // TC-M16：死信统计（时间范围筛选 + 口径）
    // ==================================================================

    @Test
    @DisplayName("TC-M16：死信统计按时间范围筛选，成功率与最久待重试时间口径正确")
    void deadLetterStatShouldRespectTimeRange() throws Exception {
        String admin = login("admin", "123456");

        // 范围内：待重试 1 条（重试 2 次）
        insertDeadLetter(FIXTURE_ID_BASE + 201, FIXTURE_ID_BASE + 301, 0, 2,
                LocalDateTime.of(2026, 3, 1, 8, 0, 0));
        // 范围内：已成功 1 条（重试 1 次）
        insertDeadLetter(FIXTURE_ID_BASE + 202, FIXTURE_ID_BASE + 302, 1, 1,
                LocalDateTime.of(2026, 3, 1, 9, 0, 0));
        // 范围内：已归档 1 条（重试 5 次）
        insertDeadLetter(FIXTURE_ID_BASE + 203, FIXTURE_ID_BASE + 303, 2, 5,
                LocalDateTime.of(2026, 3, 1, 10, 0, 0));
        // 范围外：待重试 1 条
        insertDeadLetter(FIXTURE_ID_BASE + 204, FIXTURE_ID_BASE + 304, 0, 0,
                LocalDateTime.of(2026, 4, 1, 8, 0, 0));

        JsonNode stat = callJson(admin, "/api/monitor/dl-stat",
                "startTime", DL_WINDOW_START, "endTime", DL_WINDOW_END).path("data").path("data");

        assertThat(stat.path("total").asLong()).as("范围内共 3 条死信").isEqualTo(3L);
        assertThat(stat.path("pending").asLong()).isEqualTo(1L);
        assertThat(stat.path("success").asLong()).isEqualTo(1L);
        assertThat(stat.path("archived").asLong()).isEqualTo(1L);
        assertThat(stat.path("retrySuccessRate").asDouble()).as("1/3").isEqualTo(0.3333D);
        assertThat(stat.path("maxRetryCount").asLong()).isEqualTo(5L);
        assertThat(stat.path("oldestPendingTime").asText()).startsWith("2026-03-01");
    }

    // ==================================================================
    // TC-M17：健康探测
    // ==================================================================

    @Test
    @DisplayName("TC-M17：健康探测返回 MySQL / Redis / MinIO / Milvus 四组件状态，接口自身始终可用")
    void healthCheckShouldReportAllComponents() throws Exception {
        String admin = login("admin", "123456");

        JsonNode body = callJson(admin, "/api/monitor/health-check");
        JsonNode data = body.path("data");
        assertThat(data.path("status").asText())
                .as("本地依赖齐全时整体应为 UP（若某依赖未启动则为 DEGRADED，同样属于合法返回）")
                .isIn("UP", "DEGRADED");
        assertThat(data.path("checkedAt").asText()).isNotBlank();

        JsonNode components = data.path("components");
        assertThat(components.size()).isEqualTo(4);
        List<String> names = new ArrayList<>();
        components.forEach(node -> names.add(node.path("name").asText()));
        assertThat(names).containsExactly("MYSQL", "REDIS", "MINIO", "MILVUS");
        components.forEach(node -> {
            assertThat(node.path("status").asText()).isIn("UP", "DOWN");
            assertThat(node.path("latencyMs").asLong()).isGreaterThanOrEqualTo(0L);
        });
        // 本地环境 MySQL / Redis / MinIO / Milvus 均已启动（测试基线要求），这里按 UP 断言
        components.forEach(node -> assertThat(node.path("status").asText())
                .as("组件 %s 应连通（错误信息：%s）", node.path("name").asText(), node.path("error").asText())
                .isEqualTo("UP"));
        assertThat(data.path("status").asText()).isEqualTo("UP");
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    /**
     * 清理监控缓存（本用例独占 kb:monitor:* 命名空间）。
     */
    private void clearCacheKeys() {
        Set<String> keys = redisTemplate.keys("kb:monitor:*");
        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
    }

    /**
     * 调用接口并返回 JSON 根节点。
     *
     * <p>查询参数一律走 {@code .param(...)} 而不是拼进 URL：
     * {@code MockMvc} 不会对 URL 里的 {@code %20} 做二次解码，
     * 时间参数（含空格）会被原样当成 {@code 2026-01-01%2000:00:00} 导致格式校验失败。</p>
     *
     * @param token     令牌
     * @param path      路径
     * @param keyValues 查询参数键值对（可空）
     * @return JSON
     * @throws Exception 请求失败
     */
    private JsonNode callJson(String token, String path, String... keyValues) throws Exception {
        var request = get(path).header("Authorization", "Bearer " + token);
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            request = request.param(keyValues[i], keyValues[i + 1]);
        }
        String body = mockMvc.perform(request)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body);
    }

    /**
     * 插入一条解析任务 fixture。
     *
     * @param id          任务ID
     * @param docId       文档ID（合成，不存在也允许）
     * @param status      任务状态
     * @param retryCount  重试次数
     * @param durationMs  耗时
     * @param createTime  创建时间（同时作为完成时间）
     */
    private void insertParseTask(long id, long docId, int status, int retryCount, long durationMs,
                                 LocalDateTime createTime) {
        jdbcTemplate.update("INSERT INTO kb_document_parse_task "
                        + "(id, doc_id, kb_id, task_status, retry_count, max_retry, finished_at, duration_ms, "
                        + "create_time, update_time) VALUES (?, ?, ?, ?, ?, 3, ?, ?, ?, ?)",
                id, docId, 1L, status, retryCount, createTime, durationMs, createTime, createTime);
        createdTaskIds.add(id);
    }

    /**
     * 插入一条向量死信 fixture。
     *
     * @param id         死信ID
     * @param docId      文档ID
     * @param status     状态（0 待重试 / 1 已成功 / 2 已归档）
     * @param retryCount 重试次数
     * @param createTime 创建时间
     */
    private void insertDeadLetter(long id, long docId, int status, int retryCount, LocalDateTime createTime) {
        jdbcTemplate.update("INSERT INTO kb_vector_delete_dl "
                        + "(id, doc_id, kb_id, retry_count, max_retry, status, create_time, update_time) "
                        + "VALUES (?, ?, ?, ?, 5, ?, ?, ?)",
                id, docId, 1L, retryCount, status, createTime, createTime);
        createdDlIds.add(id);
    }

    /**
     * 执行计数查询。
     *
     * @param sql    语句
     * @param params 参数
     * @return 计数
     */
    private long queryLong(String sql, Object... params) {
        Long value = jdbcTemplate.queryForObject(sql, Long.class, params);
        return value == null ? 0L : value;
    }

    /**
     * 通过接口创建知识库（同时产生审计记录）。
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
        long kbId = objectMapper.readTree(body).path("data").path("id").asLong();
        createdKbIds.add(kbId);
        return kbId;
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
