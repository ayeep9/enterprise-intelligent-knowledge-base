package com.enterprise.kb.migration;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 版本化数据库迁移配置（E-05）。
 *
 * <p>默认关闭：本机开发沿用 application-dev.yml 里既有的初始化方式，不受影响；
 * docker / isolated 两套编排由环境变量 {@code APP_MIGRATION_ENABLED=true} 打开。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@ConfigurationProperties(prefix = SchemaMigrationProperties.PREFIX)
public class SchemaMigrationProperties {

    /** 配置前缀。 */
    public static final String PREFIX = "app.migration";

    /** 是否在启动时执行版本化迁移。 */
    private boolean enabled = false;

    /** 脚本位置（Spring Resource 通配符），脚本名必须以数字前缀标识版本。 */
    private String locations = "classpath:db/*.sql";

    /** 单个脚本失败时是否阻断启动（生产/测试环境应为 true，避免"带病启动"）。 */
    private boolean failOnError = true;

    /** 存量库基线接管：迁移表为空但业务表已存在时，把现有脚本登记为已执行而不重复执行。 */
    private boolean adoptExistingBaseline = true;
}
