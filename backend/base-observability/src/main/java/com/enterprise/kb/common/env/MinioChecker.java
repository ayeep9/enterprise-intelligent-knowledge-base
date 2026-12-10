package com.enterprise.kb.common.env;

import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;

/**
 * 【E-06】MinIO 连通性检查器。
 *
 * <p>用 MinIO 自带的存活探针 {@code GET /minio/health/live}：返回 200 即"进程在、磁盘可写"。
 * 该接口不需要鉴权、不消耗 bucket 配额，也不读写任何对象——比"列 bucket"更轻且不会因权限配置
 * 误判。端点支持 {@code app.env.health-check.components.minio.endpoint} 覆盖。</p>
 *
 * @author 企业智能知识库项目组
 */
public class MinioChecker extends AbstractHealthChecker {

    /** 组件名 */
    public static final String COMPONENT = "minio";

    /** MinIO 存活探针路径 */
    public static final String LIVENESS_PATH = "/minio/health/live";

    private final String endpoint;

    /**
     * 构造。
     *
     * @param endpoint        形如 {@code http://minio:9000}
     * @param strong          是否强依赖
     * @param retryCount      重试次数
     * @param retryBackoffMs  重试间隔
     */
    public MinioChecker(String endpoint, boolean strong, int retryCount, long retryBackoffMs) {
        super(COMPONENT, strong, retryCount, retryBackoffMs);
        this.endpoint = endpoint;
    }

    @Override
    protected String doCheck(int timeoutMs) throws Exception {
        if (endpoint == null || endpoint.isBlank()) {
            throw new IllegalStateException("kb.minio.endpoint 未配置");
        }
        String base = endpoint.endsWith("/") ? endpoint.substring(0, endpoint.length() - 1) : endpoint;
        URL url = URI.create(base + LIVENESS_PATH).toURL();
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        try {
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(timeoutMs);
            connection.setReadTimeout(timeoutMs);
            connection.setInstanceFollowRedirects(false);
            int status = connection.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) {
                throw new IllegalStateException("health/live 返回 HTTP " + status);
            }
            return "GET " + LIVENESS_PATH + " -> 200";
        } finally {
            connection.disconnect();
        }
    }
}
