package com.enterprise.kb.common.env;

import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;

/**
 * 【E-06】Nacos 配置中心检查器。
 *
 * <p><b>为什么单独存在</b>：Nacos 是强依赖——配置拉不到时 {@code @RefreshScope} 的 Bean 会拿默认值，
 * 表面能启动、实际行为全错（例如缓存/预热开关与线上意图不符）。所以在有 Nacos 的环境里，
 * 启动前必须确认"配置中心已经能对外服务"。</p>
 *
 * <p><b>探测方式</b>：Nacos 2.x 提供无需鉴权的就绪接口
 * {@code GET /nacos/v1/console/health/readiness}（返回 200 表示配置与命名服务均已就绪）。
 * 部分老版本/裁剪镜像没有该接口，会回落到 {@code /nacos/v1/ns/operator/metrics}；
 * 两者都 404 才判定失败，避免误杀。</p>
 *
 * <p><b>没有 Nacos 的环境</b>（如 E-05 的 docker 编排）：用
 * {@code app.env.health-check.components.nacos.enabled=false} 直接关掉，不会产生任何连接。</p>
 *
 * @author 企业智能知识库项目组
 */
public class NacosConfigChecker extends AbstractHealthChecker {

    /** 组件名 */
    public static final String COMPONENT = "nacos";

    /** Nacos 2.x 就绪探针 */
    public static final String READINESS_PATH = "/nacos/v1/console/health/readiness";

    /** 兼容老版本的指标接口（能返回 200 说明服务在） */
    public static final String METRICS_PATH = "/nacos/v1/ns/operator/metrics";

    private final String serverAddr;

    /**
     * 构造。
     *
     * @param serverAddr     形如 {@code 127.0.0.1:8848} 或 {@code http://nacos:8848}
     * @param strong         是否强依赖
     * @param retryCount     重试次数
     * @param retryBackoffMs 重试间隔
     */
    public NacosConfigChecker(String serverAddr, boolean strong, int retryCount, long retryBackoffMs) {
        super(COMPONENT, strong, retryCount, retryBackoffMs);
        this.serverAddr = serverAddr;
    }

    @Override
    protected String doCheck(int timeoutMs) throws Exception {
        if (serverAddr == null || serverAddr.isBlank()) {
            throw new IllegalStateException("spring.cloud.nacos.config.server-addr 未配置");
        }
        String base = serverAddr.trim();
        if (!base.startsWith("http://") && !base.startsWith("https://")) {
            base = "http://" + base;
        }
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        int readiness = status(base + READINESS_PATH, timeoutMs);
        if (readiness == HttpURLConnection.HTTP_OK) {
            return "GET " + READINESS_PATH + " -> 200";
        }
        int metrics = status(base + METRICS_PATH, timeoutMs);
        if (metrics == HttpURLConnection.HTTP_OK) {
            return "GET " + METRICS_PATH + " -> 200（readiness 不可用，已回落）";
        }
        throw new IllegalStateException("readiness 返回 HTTP " + readiness + "，metrics 返回 HTTP " + metrics);
    }

    /**
     * 发起一次 GET 并返回状态码（网络异常直接抛，交给基类重试与归因）。
     *
     * @param urlString 完整 URL
     * @param timeoutMs 超时
     * @return HTTP 状态码
     * @throws Exception 网络异常
     */
    private int status(String urlString, int timeoutMs) throws Exception {
        URL url = URI.create(urlString).toURL();
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        try {
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(timeoutMs);
            connection.setReadTimeout(timeoutMs);
            connection.setInstanceFollowRedirects(false);
            return connection.getResponseCode();
        } finally {
            connection.disconnect();
        }
    }
}
