package com.enterprise.kb.common.env;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Properties;

/**
 * 【E-06】MySQL 连通性检查器。
 *
 * <p>用 {@link DriverManager} 直连而不是注入 {@code DataSource}：预检发生在 Bean 初始化之前，
 * 此时 Hikari 池还没建；而且"预检先建一个池再扔掉"既慢又会污染连接数统计。
 * 探测动作只有 {@link Connection#isValid(int)}，不发任何 SQL、不碰任何表。</p>
 *
 * @author 企业智能知识库项目组
 */
public class MysqlChecker extends AbstractHealthChecker {

    /** 组件名（与配置键、指标 tag 一致） */
    public static final String COMPONENT = "mysql";

    private final String url;

    private final String username;

    private final String password;

    /**
     * 构造。
     *
     * @param url             JDBC URL
     * @param username        用户名
     * @param password        密码
     * @param strong          是否强依赖
     * @param retryCount      重试次数
     * @param retryBackoffMs  重试间隔
     */
    public MysqlChecker(String url, String username, String password,
                        boolean strong, int retryCount, long retryBackoffMs) {
        super(COMPONENT, strong, retryCount, retryBackoffMs);
        this.url = url;
        this.username = username;
        this.password = password;
    }

    @Override
    protected String doCheck(int timeoutMs) throws Exception {
        if (url == null || url.isBlank()) {
            throw new IllegalStateException("spring.datasource.url 未配置");
        }
        int loginTimeoutSeconds = Math.max(1, (timeoutMs + 999) / 1000);
        DriverManager.setLoginTimeout(loginTimeoutSeconds);
        Properties properties = new Properties();
        if (username != null && !username.isBlank()) {
            properties.setProperty("user", username);
        }
        if (password != null) {
            properties.setProperty("password", password);
        }
        try (Connection connection = DriverManager.getConnection(url, properties)) {
            if (!connection.isValid(loginTimeoutSeconds)) {
                throw new IllegalStateException("连接建立但 isValid=false");
            }
            String product = connection.getMetaData().getDatabaseProductName()
                    + " " + connection.getMetaData().getDatabaseProductVersion();
            return "isValid ok, " + product;
        }
    }
}
