package com.enterprise.kb.storage;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 【P2-30】统一对象存储配置，对应 {@code kb.storage.*}。
 *
 * <pre>
 * kb:
 *   storage:
 *     type: minio          # minio / seaweed / oss（默认 minio，兼容存量）
 *     endpoint: http://127.0.0.1:9000
 *     access-key: xxx
 *     secret-key: xxx
 *     bucket: kb-documents
 * </pre>
 *
 * <p><b>兼容旧配置</b>：{@code kb.minio.*} 仍然生效（本地 {@code application-local.yml}、
 * 部署环境变量 {@code KB_MINIO_*}、历史测试属性都无需改动）——
 * 只要 {@code kb.storage.*} 未显式配置，就回落到旧键，见
 * {@link #applyLegacyFallback(StorageProperties.LegacyMinio)}。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.storage")
public class StorageProperties {

    /** 存储类型：minio / seaweed / oss */
    public static final String TYPE_MINIO = "minio";

    /** SeaweedFS（S3 网关） */
    public static final String TYPE_SEAWEED = "seaweed";

    /** 阿里云 OSS / 腾讯 COS 等兼容 S3 的云存储 */
    public static final String TYPE_OSS = "oss";

    /** 存储类型（默认 minio，保证存量环境零改动） */
    private String type = TYPE_MINIO;

    /** 服务端点，如 http://127.0.0.1:9000 或 https://oss-cn-hangzhou.aliyuncs.com */
    private String endpoint;

    /** 访问密钥 */
    private String accessKey;

    /** 密钥 */
    private String secretKey;

    /** 存储桶名称 */
    private String bucket = "kb-documents";

    /** 桶名是否被显式配置过（供旧键 kb.minio.bucket 回填判断，见 {@link #setBucket}） */
    private boolean bucketExplicitlyConfigured;

    /** 预签名地址默认有效期（秒），与历史行为保持一致（1 小时） */
    private int presignExpireSeconds = 3600;

    /**
     * 用旧配置 {@code kb.minio.*} 回填未显式配置的项（仅在对应新键为空时生效）。
     *
     * @param legacy 旧配置（可为 null）
     */
    public void applyLegacyFallback(LegacyMinio legacy) {
        if (legacy == null) {
            return;
        }
        if (isBlank(endpoint)) {
            endpoint = legacy.getEndpoint();
        }
        if (isBlank(accessKey)) {
            accessKey = legacy.getAccessKey();
        }
        if (isBlank(secretKey)) {
            secretKey = legacy.getSecretKey();
        }
        if (!bucketExplicitlyConfigured && !isBlank(legacy.getBucket())) {
            bucket = legacy.getBucket();
        }
    }

    /**
     * 显式设置桶名（Spring 绑定时调用）。
     *
     * <p>桶名有默认值（{@code kb-documents}），因此单独记录"用户是否配置过"——
     * 否则只配了 {@code kb.minio.bucket} 的存量环境会被默认值覆盖，产生行为变化。</p>
     *
     * @param bucket 桶名
     */
    public void setBucket(String bucket) {
        this.bucket = bucket;
        this.bucketExplicitlyConfigured = true;
    }

    /**
     * 是否为 MinIO 类型。
     *
     * @return true=minio
     */
    public boolean isMinio() {
        return TYPE_MINIO.equalsIgnoreCase(type);
    }

    /**
     * 配置是否完整（MinIO/SeaweedFS/OSS 都需要端点与凭据）。
     *
     * @return true=完整
     */
    public boolean isComplete() {
        return !isBlank(endpoint) && !isBlank(accessKey) && !isBlank(secretKey);
    }

    /**
     * 缺失项提示（用于启动快速失败，明确指出改哪个键）。
     *
     * @return 提示文案；配置完整时返回空串
     */
    public String missingHint() {
        StringBuilder sb = new StringBuilder();
        if (isBlank(endpoint)) {
            sb.append("kb.storage.endpoint ");
        }
        if (isBlank(accessKey)) {
            sb.append("kb.storage.access-key ");
        }
        if (isBlank(secretKey)) {
            sb.append("kb.storage.secret-key ");
        }
        return sb.toString().trim();
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /**
     * 旧配置 {@code kb.minio.*}（仅用于兼容回填，新环境请用 {@code kb.storage.*}）。
     */
    @Getter
    @Setter
    @Component
    @ConfigurationProperties(prefix = "kb.minio")
    public static class LegacyMinio {

        /** 服务端点 */
        private String endpoint;

        /** 访问密钥 */
        private String accessKey;

        /** 密钥 */
        private String secretKey;

        /** 存储桶名称（旧默认值与历史一致） */
        private String bucket;
    }
}
