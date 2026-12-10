package com.enterprise.kb.common.env;

import com.enterprise.kb.common.error.ErrorCode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【E-06】健康检查器单元测试（纯 UT，不启动 Spring）。
 *
 * <p>覆盖三件事：</p>
 * <ol>
 *     <li>基类的重试 / 超时 / 错误码映射是否按约定收敛（不向上抛异常）；</li>
 *     <li>各实现面对"端口可达 / 不可达 / 返回非 200"时的判定；</li>
 *     <li>结果对象与日志文本的口径（日志文本被大盘按 {@code component=UP(ms)} 解析）。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("E-06 健康检查器")
class HealthCheckerTest {

    private HttpServer httpServer;

    private ServerSocket serverSocket;

    @AfterEach
    void tearDown() throws Exception {
        if (httpServer != null) {
            httpServer.stop(0);
            httpServer = null;
        }
        if (serverSocket != null) {
            serverSocket.close();
            serverSocket = null;
        }
    }

    @Test
    @DisplayName("TC-HC01 探测成功：返回 UP、SUCCESS 码，并记录耗时")
    void successReturnsUp() {
        StubChecker checker = new StubChecker("demo", true, 0, 0L, () -> "ok-detail");

        HealthResult result = checker.check(500);

        assertThat(result.up()).isTrue();
        assertThat(result.component()).isEqualTo("demo");
        assertThat(result.errorCode()).isEqualTo(ErrorCode.SUCCESS);
        assertThat(result.message()).isEqualTo("ok-detail");
        assertThat(result.costMs()).isGreaterThanOrEqualTo(0L);
        assertThat(result.shortText()).startsWith("demo=UP(");
    }

    @Test
    @DisplayName("TC-HC02 首次失败后重试成功：attempt=2 时才 UP")
    void retryThenSuccess() {
        AtomicInteger attempts = new AtomicInteger();
        StubChecker checker = new StubChecker("demo", false, 2, 0L, () -> {
            if (attempts.incrementAndGet() < 2) {
                throw new IllegalStateException("first attempt failed");
            }
            return "ok-after-retry";
        });

        HealthResult result = checker.check(500);

        assertThat(result.up()).isTrue();
        assertThat(result.message()).isEqualTo("ok-after-retry");
        assertThat(attempts.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("TC-HC03 重试耗尽：返回 DOWN，错误码 50002（依赖不可用）")
    void retryExhaustedReturnsDown() {
        AtomicInteger attempts = new AtomicInteger();
        StubChecker checker = new StubChecker("demo", false, 1, 0L, () -> {
            attempts.incrementAndGet();
            throw new IllegalStateException("still down");
        });

        HealthResult result = checker.check(500);

        assertThat(result.up()).isFalse();
        assertThat(result.errorCode()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE);
        assertThat(result.message()).contains("still down");
        assertThat(attempts.get()).isEqualTo(2);
        assertThat(result.shortText()).startsWith("demo=DOWN(");
    }

    @Test
    @DisplayName("TC-HC04 超时异常：错误码归为 50001（依赖超时）而非 50002")
    void timeoutMapsToDependencyTimeout() {
        StubChecker checker = new StubChecker("demo", true, 0, 0L, () -> {
            throw new SocketTimeoutException("connect timed out");
        });

        HealthResult result = checker.check(300);

        assertThat(result.up()).isFalse();
        assertThat(result.errorCode()).isEqualTo(ErrorCode.DEPENDENCY_TIMEOUT);
    }

    @Test
    @DisplayName("TC-HC05 根因消息提取：包装异常也能拿到最内层原因")
    void rootMessageIsExtracted() {
        StubChecker checker = new StubChecker("demo", false, 0, 0L, () -> {
            throw new RuntimeException("wrapper", new IllegalStateException("inner-cause"));
        });

        HealthResult result = checker.check(300);

        assertThat(result.up()).isFalse();
        assertThat(result.message()).isEqualTo("inner-cause");
    }

    @Test
    @DisplayName("TC-HC06 MinIO 探针：health/live 返回 200 时判定 UP")
    void minioUpOnHealthyEndpoint() throws Exception {
        httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpServer.createContext(MinioChecker.LIVENESS_PATH, exchange -> {
            byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        httpServer.start();
        String endpoint = "http://127.0.0.1:" + httpServer.getAddress().getPort();
        MinioChecker checker = new MinioChecker(endpoint, false, 0, 0L);

        HealthResult result = checker.check(1000);

        assertThat(result.up()).isTrue();
        assertThat(result.message()).contains("-> 200");
    }

    @Test
    @DisplayName("TC-HC07 MinIO 探针：返回 503 时判定 DOWN 且带状态码")
    void minioDownOnUnhealthyEndpoint() throws Exception {
        httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpServer.createContext(MinioChecker.LIVENESS_PATH, exchange -> {
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        httpServer.start();
        String endpoint = "http://127.0.0.1:" + httpServer.getAddress().getPort();
        MinioChecker checker = new MinioChecker(endpoint, false, 0, 0L);

        HealthResult result = checker.check(1000);

        assertThat(result.up()).isFalse();
        assertThat(result.message()).contains("503");
        assertThat(result.errorCode()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    @Test
    @DisplayName("TC-HC08 Milvus 探针：TCP 端口可连即 UP，不可连即 DOWN")
    void milvusUsesTcpProbe() throws Exception {
        serverSocket = new ServerSocket(0);
        int port = serverSocket.getLocalPort();
        HealthResult up = new MilvusChecker("127.0.0.1", port, false, 0, 0L).check(800);
        assertThat(up.up()).isTrue();

        serverSocket.close();
        serverSocket = null;
        HealthResult down = new MilvusChecker("127.0.0.1", port, true, 0, 0L).check(300);
        assertThat(down.up()).isFalse();
        assertThat(down.errorCode()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    @Test
    @DisplayName("TC-HC09 Redis 探针：+PONG 判定 UP；端口关闭判定 DOWN")
    void redisUsesRespPing() throws Exception {
        serverSocket = new ServerSocket(0);
        int port = serverSocket.getLocalPort();
        Thread fakeRedis = new Thread(() -> {
            try (Socket socket = serverSocket.accept();
                 BufferedReader in = new BufferedReader(
                         new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                 BufferedWriter out = new BufferedWriter(
                         new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))) {
                // 必须"先读命令再回包"：若先写后关，客户端写 PING 会触发 RST，导致读侧报连接重置
                String line;
                while ((line = in.readLine()) != null) {
                    String reply = line.trim().toUpperCase(java.util.Locale.ROOT).startsWith("PING")
                            ? "+PONG" : "-ERR unknown";
                    out.write(reply + "\r\n");
                    out.flush();
                }
            } catch (Exception ignored) {
                // 测试结束时会关闭端口，属预期
            }
        });
        fakeRedis.setDaemon(true);
        fakeRedis.start();

        HealthResult up = new RedisChecker("127.0.0.1", port, null, false, 0, 0L).check(1000);
        assertThat(up.up()).isTrue();
        assertThat(up.message()).contains("PONG");

        serverSocket.close();
        serverSocket = null;
        HealthResult down = new RedisChecker("127.0.0.1", port, null, false, 0, 0L).check(300);
        assertThat(down.up()).isFalse();
    }

    @Test
    @DisplayName("TC-HC10 Nacos 探针：readiness 200 判定 UP")
    void nacosUsesReadinessProbe() throws Exception {
        httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpServer.createContext(NacosConfigChecker.READINESS_PATH, exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        httpServer.start();
        String serverAddr = "127.0.0.1:" + httpServer.getAddress().getPort();
        NacosConfigChecker checker = new NacosConfigChecker(serverAddr, true, 0, 0L);

        HealthResult result = checker.check(1000);

        assertThat(result.up()).isTrue();
        assertThat(result.message()).contains("readiness");
    }

    @Test
    @DisplayName("TC-HC11 配置规整：超时/重试/退避的非法值被夹到安全区间")
    void propertiesClampUnsafeValues() {
        EnvironmentHealthCheckProperties props = new EnvironmentHealthCheckProperties();
        props.setConnectTimeoutMs(1);
        props.setRetryCount(99);
        props.setRetryBackoffMs(-5L);
        props.setStrategy("  fail_fast ");

        assertThat(props.safeConnectTimeoutMs()).isEqualTo(200);
        assertThat(props.safeRetryCount()).isEqualTo(5);
        assertThat(props.safeRetryBackoffMs()).isZero();
        assertThat(props.failFast()).isTrue();
        assertThat(EnvironmentHealthCheckProperties.Component.of(true, true).resolveTimeoutMs(2000))
                .isEqualTo(2000);
    }

    /**
     * 可编程的假检查器：把"探测行为"以 lambda 注入，避免为每个分支写一个类。
     */
    private static final class StubChecker extends AbstractHealthChecker {

        private final Probe probe;

        private StubChecker(String component, boolean strong, int retryCount, long retryBackoffMs, Probe probe) {
            super(component, strong, retryCount, retryBackoffMs);
            this.probe = probe;
        }

        @Override
        protected String doCheck(int timeoutMs) throws Exception {
            return probe.run();
        }
    }

    /**
     * 探测动作。
     */
    @FunctionalInterface
    private interface Probe {

        /**
         * 执行探测。
         *
         * @return 成功描述
         * @throws Exception 失败
         */
        String run() throws Exception;
    }
}
