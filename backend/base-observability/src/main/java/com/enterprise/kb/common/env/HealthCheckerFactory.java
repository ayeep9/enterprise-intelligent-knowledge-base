package com.enterprise.kb.common.env;

import org.springframework.core.env.Environment;

import java.util.ArrayList;
import java.util.List;

/**
 * 【E-06】按环境与配置装配健康检查器。
 *
 * <p>所有地址都从 {@link Environment} 现取，<b>不注入任何 Bean</b>：这是预检能在
 * {@code ApplicationPreparedEvent} 阶段工作的前提。取值顺序与业务侧完全一致
 * （同一个 {@code spring.datasource.url} / {@code kb.milvus.host} / {@code kb.minio.endpoint}），
 * 避免"预检连 A、业务连 B"的假阳性。</p>
 *
 * @author 企业智能知识库项目组
 */
public final class HealthCheckerFactory {

    private HealthCheckerFactory() {
    }

    /**
     * 构建启用的检查器列表（顺序固定：nacos、mysql、redis、milvus、minio）。
     *
     * @param env   环境
     * @param props 预检配置
     * @return 检查器列表（未启用的组件不会出现在列表中）
     */
    public static List<HealthChecker> create(Environment env, EnvironmentHealthCheckProperties props) {
        List<HealthChecker> checkers = new ArrayList<>();
        int retry = props.safeRetryCount();
        long backoff = props.safeRetryBackoffMs();
        EnvironmentHealthCheckProperties.Components components = props.getComponents();

        if (components.getNacos().isEnabled()) {
            String serverAddr = env.getProperty("spring.cloud.nacos.config.server-addr", "");
            checkers.add(new NacosConfigChecker(serverAddr, components.getNacos().isStrong(), retry, backoff));
        }
        if (components.getMysql().isEnabled()) {
            String url = env.getProperty("spring.datasource.url", "");
            String username = env.getProperty("spring.datasource.username", "");
            String password = env.getProperty("spring.datasource.password", "");
            checkers.add(new MysqlChecker(url, username, password, components.getMysql().isStrong(), retry, backoff));
        }
        if (components.getRedis().isEnabled()) {
            String host = env.getProperty("spring.data.redis.host", "127.0.0.1");
            Integer redisPort = env.getProperty("spring.data.redis.port", Integer.class);
            int port = redisPort == null ? 6379 : redisPort;
            String password = env.getProperty("spring.data.redis.password", "");
            checkers.add(new RedisChecker(host, port, password, components.getRedis().isStrong(), retry, backoff));
        }
        if (components.getMilvus().isEnabled()) {
            String host = env.getProperty("kb.milvus.host", "127.0.0.1");
            Integer milvusPort = env.getProperty("kb.milvus.port", Integer.class);
            int port = milvusPort == null ? 19530 : milvusPort;
            checkers.add(new MilvusChecker(host, port, components.getMilvus().isStrong(), retry, backoff));
        }
        if (components.getMinio().isEnabled()) {
            String endpoint = env.getProperty("kb.minio.endpoint");
            if (endpoint == null || endpoint.isBlank()) {
                endpoint = components.getMinio().getEndpoint();
            }
            checkers.add(new MinioChecker(endpoint, components.getMinio().isStrong(), retry, backoff));
        }
        return checkers;
    }

    /**
     * 取组件级超时（未配置则用全局值）。
     *
     * @param props     预检配置
     * @param component 组件名
     * @return 生效超时
     */
    public static int resolveTimeout(EnvironmentHealthCheckProperties props, String component) {
        EnvironmentHealthCheckProperties.Component config = props.getComponents().asMap().get(component);
        if (config == null) {
            return props.safeConnectTimeoutMs();
        }
        return config.resolveTimeoutMs(props.safeConnectTimeoutMs());
    }
}
