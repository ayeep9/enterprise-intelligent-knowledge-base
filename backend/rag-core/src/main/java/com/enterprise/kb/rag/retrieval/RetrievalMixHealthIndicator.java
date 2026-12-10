package com.enterprise.kb.rag.retrieval;

import com.enterprise.kb.rag.hybrid.Bm25Retriever;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 【P4-01】检索链路健康指标：分别探测向量库（Milvus）与关键词索引（MySQL 全文索引）。
 *
 * <p><b>为什么单独一个 HealthIndicator 而不是复用 env-precheck</b>：E-06 的预检是"启动期一次性、
 * 强依赖失败即拒启"的语义；检索源属于<b>运行期可降级</b>能力（Milvus 挂了还有 BM25、BM25 挂了
 * 还有向量），把它塞进启动强依赖会让"向量库短暂抖动"变成"服务起不来"。因此这里只做
 * {@code /actuator/health} 的<b>观测项</b>：任一源不可用 → {@code STATUS_DOWN()} 且带上原因，
 * 但**不会**影响应用启动，也不会被 E-07 的强依赖规则判成整体 DOWN（它是独立 indicator）。</p>
 *
 * <p>探测手段与 E-06 保持一致：Milvus 用 TCP 连通性（gRPC 端口就绪即可），
 * MySQL 用 {@code information_schema.STATISTICS} 查全文索引是否存在
 * （索引被误删是"BM25 静默退化成全表扫描"最常见的原因，值得单独探测）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component("ragRetrievalHealthIndicator")
public class RetrievalMixHealthIndicator implements HealthIndicator {

    /** Milvus 全文索引名（P3-16 创建，见 db/33-rag-chunk-fulltext.sql） */
    public static final String FULLTEXT_INDEX = "ft_chunk_content";

    /** 表名 */
    public static final String TABLE = "kb_chunk";

    private static final int DEFAULT_TIMEOUT_MS = 1500;

    private final RetrievalProperties properties;
    private final Environment environment;

    @Autowired
    public RetrievalMixHealthIndicator(RetrievalProperties properties, Environment environment) {
        this.properties = properties;
        this.environment = environment;
    }

    /**
     * 健康检查入口：总开关关闭时只回报"未启用"，不发起任何探测。
     *
     * @return 健康状态
     */
    @Override
    public Health health() {
        Health.Builder builder = Health.up();
        builder.withDetail("mixEnabled", properties.isEnabled());
        if (!properties.active()) {
            return builder.withDetail("status", "DISABLED")
                    .withDetail("reason", "app.rag.retrieval.enabled=false 或两路均被关闭")
                    .build();
        }
        boolean vectorUp = checkVector(builder);
        boolean bm25Up = checkBm25(builder);
        builder.withDetail("fusion", properties.effectiveFusion().name())
                .withDetail("rerankThreshold", properties.safeThreshold());
        if (!vectorUp && properties.isVectorUsable()) {
            return builder.down().withDetail("status", "VECTOR_DOWN").build();
        }
        if (!bm25Up && properties.isBm25Usable() && !properties.isVectorUsable()) {
            // 只有关键词一路可用且它挂了，才算整体不可用；否则视为"可降级"
            return builder.down().withDetail("status", "BM25_DOWN").build();
        }
        return builder.withDetail("status", bm25Up ? "UP" : "DEGRADED").build();
    }

    /**
     * 探测 Milvus（TCP 连通性）。
     */
    private boolean checkVector(Health.Builder builder) {
        if (!properties.isVectorUsable()) {
            builder.withDetail("vector", "DISABLED");
            return false;
        }
        String host = environment.getProperty("kb.milvus.host", "127.0.0.1");
        int port = environment.getProperty("kb.milvus.port", Integer.class, 19530);
        long start = System.currentTimeMillis();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), DEFAULT_TIMEOUT_MS);
            builder.withDetail("vector", "UP")
                    .withDetail("vectorAddress", host + ":" + port)
                    .withDetail("vectorCostMs", System.currentTimeMillis() - start);
            return true;
        } catch (Exception ex) {
            builder.withDetail("vector", "DOWN")
                    .withDetail("vectorAddress", host + ":" + port)
                    .withDetail("vectorError", rootMessage(ex));
            log.warn("【P4-01】向量库探测失败 | {}:{} | {}", host, port, rootMessage(ex));
            return false;
        }
    }

    /**
     * 探测关键词索引（MySQL 全文索引是否存在）。
     */
    private boolean checkBm25(Health.Builder builder) {
        if (!properties.isBm25Usable()) {
            builder.withDetail("bm25", "DISABLED");
            return false;
        }
        String url = environment.getProperty("spring.datasource.url");
        String username = environment.getProperty("spring.datasource.username");
        String password = environment.getProperty("spring.datasource.password");
        if (url == null || url.isBlank()) {
            builder.withDetail("bm25", "UNKNOWN").withDetail("bm25Error", "未配置 spring.datasource.url");
            return false;
        }
        long start = System.currentTimeMillis();
        try (Connection connection = DriverManager.getConnection(url, username, password)) {
            boolean exists = indexExists(connection);
            builder.withDetail("bm25", exists ? "UP" : "MISSING_INDEX")
                    .withDetail("bm25Index", FULLTEXT_INDEX)
                    .withDetail("bm25CostMs", System.currentTimeMillis() - start);
            if (!exists) {
                log.warn("【P4-01】关键词全文索引缺失 | 表={} | 索引={} | 请检查 db/33-rag-chunk-fulltext.sql",
                        TABLE, FULLTEXT_INDEX);
            }
            return exists;
        } catch (Exception ex) {
            builder.withDetail("bm25", "DOWN").withDetail("bm25Error", rootMessage(ex));
            log.warn("【P4-01】关键词索引探测失败 | {}", rootMessage(ex));
            return false;
        }
    }

    /**
     * 判断全文索引是否存在（大小写不敏感，MySQL 在不同平台对表名大小写处理不同）。
     */
    private boolean indexExists(Connection connection) throws Exception {
        String sql = "SELECT COUNT(1) FROM information_schema.STATISTICS "
                + "WHERE TABLE_SCHEMA = DATABASE() AND LOWER(TABLE_NAME) = ? AND LOWER(INDEX_NAME) = ?";
        try (var ps = connection.prepareStatement(sql)) {
            ps.setString(1, TABLE.toLowerCase());
            ps.setString(2, FULLTEXT_INDEX.toLowerCase());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) > 0;
            }
        }
    }

    private String rootMessage(Throwable ex) {
        Throwable cause = ex;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        String message = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
        return message.length() > 200 ? message.substring(0, 200) + "…" : message;
    }
}
