package com.enterprise.kb.rag.history.archive;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.cloud.context.config.annotation.RefreshScope;
import org.springframework.stereotype.Component;

/**
 * 【P4-07】死信 CSV 归档配置（{@code app.rag.outbox.*}）。
 *
 * <p><b>为什么单独一组配置，而不是塞进 {@code app.rag.retrieval-history}</b>：
 * 归档是"导出之后往哪儿放"的存储策略，和"多久算过期"的生命周期策略是两件事，
 * 混在一起会让 TTL 的配置文档越来越长；而且归档未来可能被别的任务复用。</p>
 *
 * <p><b>默认 {@code local}</b>：本地卷导出即归档，演示环境不用多部一个 MinIO。
 * 只有显式配 {@code archive-mode: minio} 且四项凭据齐全时才会真正上传对象存储；
 * 配了 minio 但缺凭据 → 运行期自动降级回 local 并 WARN，<b>不抛异常</b>。</p>
 *
 * <p>本类不加 {@code @Validated}：{@code archive-mode} 写错时应当"降级 + 告警"，
 * 而不是让容器起不来——死信归档属于旁路能力，不能反过来拖垮主链路。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@RefreshScope
@ConfigurationProperties(prefix = "app.rag.outbox")
public class OutboxArchiveProperties {

    /** 归档模式：{@code local}（默认，本地卷）/ {@code minio}（上传对象存储）。 */
    public static final String MODE_LOCAL = "local";

    /** 归档模式：MinIO。 */
    public static final String MODE_MINIO = "minio";

    /** MinIO 归档对象前缀（bucket 内的目录）。 */
    public static final String DEFAULT_OBJECT_PREFIX = "dead-letter-archive";

    /** 归档模式，默认 local。 */
    private String archiveMode = MODE_LOCAL;

    /** MinIO 归档参数（只在 archive-mode=minio 时使用）。 */
    private Minio minio = new Minio();

    /**
     * 归一化后的归档模式：非法值一律回落 {@code local}。
     *
     * <p>不做抛异常：配置错一个字母就导致死信丢弃链路失败，代价远大于"暂时用本地卷"。</p>
     *
     * @return {@link #MODE_LOCAL} 或 {@link #MODE_MINIO}
     */
    public String normalizedMode() {
        String raw = archiveMode == null ? "" : archiveMode.trim().toLowerCase();
        return MODE_MINIO.equals(raw) ? MODE_MINIO : MODE_LOCAL;
    }

    /**
     * 是否请求了 MinIO 模式（不代表一定可用，可用性还要看凭据与客户端）。
     *
     * @return true 表示配置层面要求 minio
     */
    public boolean minioRequested() {
        return MODE_MINIO.equals(normalizedMode());
    }

    /**
     * MinIO 四项凭据是否齐全。
     *
     * <p>endpoint/bucket 必填；access-key 与 secret-key 允许为空——为空时回退复用
     * {@code kb.storage.*} 那份凭据（绝大多数环境的归档桶和文档桶是同一套账号）。</p>
     *
     * @return true 表示可以尝试上传
     */
    public boolean minioConfigured() {
        Minio cfg = minio == null ? new Minio() : minio;
        return !isBlank(cfg.getEndpoint()) && !isBlank(cfg.getBucket());
    }

    /**
     * 生效的对象前缀：空值回落 {@link #DEFAULT_OBJECT_PREFIX}。
     *
     * @return 形如 {@code dead-letter-archive}
     */
    public String effectivePrefix() {
        Minio cfg = minio == null ? new Minio() : minio;
        String prefix = cfg.getPrefix();
        if (isBlank(prefix)) {
            return DEFAULT_OBJECT_PREFIX;
        }
        String trimmed = prefix.trim();
        return trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
    }

    /**
     * 脱敏后的配置快照（Actuator / 日志用，禁止输出 secret-key 原文）。
     *
     * @return 可直接打印的 Map
     */
    public java.util.Map<String, Object> view() {
        Minio cfg = minio == null ? new Minio() : minio;
        java.util.Map<String, Object> map = new java.util.LinkedHashMap<>();
        map.put("archiveMode", archiveMode);
        map.put("normalizedMode", normalizedMode());
        map.put("minioConfigured", minioConfigured());
        map.put("minioEndpoint", cfg.getEndpoint());
        map.put("minioBucket", cfg.getBucket());
        map.put("minioAccessKey", mask(cfg.getAccessKey()));
        map.put("minioSecretKey", mask(cfg.getSecretKey()));
        map.put("objectPrefix", effectivePrefix());
        return map;
    }

    private static String mask(String value) {
        if (isBlank(value)) {
            return "";
        }
        String v = value.trim();
        return v.length() <= 4 ? "****" : v.substring(0, 2) + "****" + v.substring(v.length() - 2);
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    /**
     * MinIO 归档参数。
     */
    @Getter
    @Setter
    public static class Minio {

        /** 对象存储地址，为空时回退 {@code kb.storage.endpoint}。 */
        private String endpoint;

        /** 归档桶名，为空时回退 {@code kb.storage.bucket}。 */
        private String bucket;

        /** 访问密钥，为空时回退 {@code kb.storage.access-key}。 */
        private String accessKey;

        /** 密钥，为空时回退 {@code kb.storage.secret-key}。 */
        private String secretKey;

        /** bucket 内前缀，默认 {@code dead-letter-archive}。 */
        private String prefix = DEFAULT_OBJECT_PREFIX;
    }
}
