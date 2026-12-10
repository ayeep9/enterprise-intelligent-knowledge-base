package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 【P3-33】集群预热配置的不可变快照。
 *
 * <p>所有运行时分支只读快照，不读 {@code @RefreshScope} 代理——避免刷新期间读到半初始化状态。</p>
 *
 * @param enable                 总开关
 * @param channelName            独立 Pub/Sub 信道
 * @param msgExpireSec           指令有效期（秒）
 * @param maxConcurrentDispatch  本机分发并发上限
 * @param allowSelfExecute       是否允许触发者本机也执行
 * @param reportEnable           【P3-34】是否上报实例快照
 * @param reportTtlSec           【P3-34】报表 TTL（秒）
 * @param reportHashPrefix       【P3-34】报表 Hash 前缀
 * @param reportMaxErrorLines    【P3-34】错误摘要条数上限
 * @param securityEnable         【P3-35】是否注入受限只读安全上下文
 * @param securityReadOnlyPermissionCode 【P3-35】受限上下文强制附加的只读权限码
 * @param securityContextTtlSec  【P3-35】临时上下文存活时长（秒）
 * @param loadedAt               快照生成时间
 * @author 企业智能知识库项目组
 */
public record RagCacheWarmupClusterConfig(boolean enable,
                                          String channelName,
                                          int msgExpireSec,
                                          int maxConcurrentDispatch,
                                          boolean allowSelfExecute,
                                          boolean reportEnable,
                                          int reportTtlSec,
                                          String reportHashPrefix,
                                          int reportMaxErrorLines,
                                          boolean securityEnable,
                                          String securityReadOnlyPermissionCode,
                                          int securityContextTtlSec,
                                          long loadedAt) {

    /**
     * 紧凑构造：统一收敛非法值（快照永远是可用状态）。
     */
    public RagCacheWarmupClusterConfig {
        String channel = channelName == null ? "" : channelName.trim();
        if (channel.isEmpty()) {
            channel = RagCacheWarmupClusterProperties.DEFAULT_CHANNEL_NAME;
        }
        if (channel.length() > RagCacheWarmupClusterProperties.MAX_CHANNEL_NAME_LENGTH) {
            channel = channel.substring(0, RagCacheWarmupClusterProperties.MAX_CHANNEL_NAME_LENGTH);
        }
        channelName = channel;
        msgExpireSec = Math.min(RagCacheWarmupClusterProperties.MAX_MSG_EXPIRE_SEC,
                Math.max(RagCacheWarmupClusterProperties.MIN_MSG_EXPIRE_SEC, msgExpireSec));
        maxConcurrentDispatch = Math.min(
                RagCacheWarmupClusterProperties.MAX_CONCURRENT_DISPATCH_LIMIT,
                Math.max(RagCacheWarmupClusterProperties.MIN_CONCURRENT_DISPATCH, maxConcurrentDispatch));
        reportTtlSec = Math.min(RagCacheWarmupClusterProperties.MAX_REPORT_TTL_SEC,
                Math.max(RagCacheWarmupClusterProperties.MIN_REPORT_TTL_SEC, reportTtlSec));
        String prefix = reportHashPrefix == null ? "" : reportHashPrefix.trim();
        if (prefix.isEmpty()) {
            prefix = RagCacheWarmupClusterProperties.DEFAULT_REPORT_HASH_PREFIX;
        }
        if (prefix.length() > RagCacheWarmupClusterProperties.MAX_REPORT_HASH_PREFIX_LENGTH) {
            prefix = prefix.substring(0, RagCacheWarmupClusterProperties.MAX_REPORT_HASH_PREFIX_LENGTH);
        }
        reportHashPrefix = prefix;
        reportMaxErrorLines = Math.min(RagCacheWarmupClusterProperties.MAX_REPORT_MAX_ERROR_LINES,
                Math.max(RagCacheWarmupClusterProperties.MIN_REPORT_MAX_ERROR_LINES, reportMaxErrorLines));
        String permCode = securityReadOnlyPermissionCode == null ? "" : securityReadOnlyPermissionCode.trim();
        if (permCode.isEmpty()) {
            permCode = RagCacheWarmupClusterProperties.DEFAULT_SECURITY_READ_ONLY_PERMISSION_CODE;
        }
        if (permCode.length() > RagCacheWarmupClusterProperties.MAX_SECURITY_PERMISSION_CODE_LENGTH) {
            permCode = permCode.substring(0, RagCacheWarmupClusterProperties.MAX_SECURITY_PERMISSION_CODE_LENGTH);
        }
        securityReadOnlyPermissionCode = permCode;
        securityContextTtlSec = Math.min(RagCacheWarmupClusterProperties.MAX_SECURITY_CONTEXT_TTL_SEC,
                Math.max(RagCacheWarmupClusterProperties.MIN_SECURITY_CONTEXT_TTL_SEC, securityContextTtlSec));
        if (loadedAt <= 0L) {
            loadedAt = System.currentTimeMillis();
        }
    }

    /**
     * 默认快照（开关关闭）。
     *
     * @return 默认配置
     */
    public static RagCacheWarmupClusterConfig defaults() {
        return new RagCacheWarmupClusterConfig(
                RagCacheWarmupClusterProperties.DEFAULT_ENABLE,
                RagCacheWarmupClusterProperties.DEFAULT_CHANNEL_NAME,
                RagCacheWarmupClusterProperties.DEFAULT_MSG_EXPIRE_SEC,
                RagCacheWarmupClusterProperties.DEFAULT_MAX_CONCURRENT_DISPATCH,
                RagCacheWarmupClusterProperties.DEFAULT_ALLOW_SELF_EXECUTE,
                RagCacheWarmupClusterProperties.DEFAULT_REPORT_ENABLE,
                RagCacheWarmupClusterProperties.DEFAULT_REPORT_TTL_SEC,
                RagCacheWarmupClusterProperties.DEFAULT_REPORT_HASH_PREFIX,
                RagCacheWarmupClusterProperties.DEFAULT_REPORT_MAX_ERROR_LINES,
                RagCacheWarmupClusterProperties.DEFAULT_SECURITY_ENABLE,
                RagCacheWarmupClusterProperties.DEFAULT_SECURITY_READ_ONLY_PERMISSION_CODE,
                RagCacheWarmupClusterProperties.DEFAULT_SECURITY_CONTEXT_TTL_SEC,
                System.currentTimeMillis());
    }

    /**
     * 从配置属性构建快照。
     *
     * @param properties 配置属性
     * @return 快照
     */
    public static RagCacheWarmupClusterConfig from(RagCacheWarmupClusterProperties properties) {
        if (properties == null) {
            return defaults();
        }
        return new RagCacheWarmupClusterConfig(
                properties.isEnable(),
                properties.safeChannelName(),
                properties.safeMsgExpireSec(),
                properties.safeMaxConcurrentDispatch(),
                properties.isAllowSelfExecute(),
                properties.isReportEnable(),
                properties.safeReportTtlSec(),
                properties.safeReportHashPrefix(),
                properties.safeReportMaxErrorLines(),
                properties.isSecurityEnable(),
                properties.safeSecurityReadOnlyPermissionCode(),
                properties.safeSecurityContextTtlSec(),
                System.currentTimeMillis());
    }

    /**
     * 开关状态。
     *
     * @return true=开启
     */
    public boolean enabled() {
        return enable;
    }

    /**
     * 分发指纹：信道或并发上限变化需要重建订阅。
     *
     * @return 指纹
     */
    public String poolFingerprint() {
        return channelName + "/" + maxConcurrentDispatch;
    }

    /**
     * 【P3-34】报表指纹：报表相关配置变化需要切换上报目标（与分发指纹分开，避免影响订阅重建判断）。
     *
     * @return 报表指纹
     */
    public String reportFingerprint() {
        return reportEnable + "/" + reportTtlSec + "/" + reportHashPrefix + "/" + reportMaxErrorLines;
    }

    /**
     * 【P3-35】安全指纹：安全配置变化后新到的集群指令按新规则执行。
     *
     * @return 安全指纹
     */
    public String securityFingerprint() {
        return securityEnable + "/" + securityReadOnlyPermissionCode + "/" + securityContextTtlSec;
    }

    /**
     * 是否与另一快照等价（用于刷新判重，避免无意义重建）。
     *
     * @param other 另一快照
     * @return true=等价
     */
    public boolean sameAs(RagCacheWarmupClusterConfig other) {
        if (other == null) {
            return false;
        }
        return enable == other.enable
                && allowSelfExecute == other.allowSelfExecute
                && msgExpireSec == other.msgExpireSec
                && maxConcurrentDispatch == other.maxConcurrentDispatch
                && reportEnable == other.reportEnable
                && reportTtlSec == other.reportTtlSec
                && reportMaxErrorLines == other.reportMaxErrorLines
                && securityEnable == other.securityEnable
                && securityContextTtlSec == other.securityContextTtlSec
                && securityReadOnlyPermissionCode.equals(other.securityReadOnlyPermissionCode)
                && channelName.equals(other.channelName)
                && reportHashPrefix.equals(other.reportHashPrefix);
    }

    /**
     * 单行摘要（打日志用）。
     *
     * @return 摘要
     */
    public String summary() {
        return "enable=" + enable
                + ", channelName=" + channelName
                + ", msgExpireSec=" + msgExpireSec
                + ", maxConcurrentDispatch=" + maxConcurrentDispatch
                + ", allowSelfExecute=" + allowSelfExecute
                + ", reportEnable=" + reportEnable
                + ", reportTtlSec=" + reportTtlSec
                + ", reportMaxErrorLines=" + reportMaxErrorLines
                + ", securityEnable=" + securityEnable
                + ", securityReadOnlyPermissionCode=" + securityReadOnlyPermissionCode
                + ", securityContextTtlSec=" + securityContextTtlSec;
    }

    /**
     * 端点视图。
     *
     * @return 有序字段
     */
    public Map<String, Object> view() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("enable", enable);
        body.put("channelName", channelName);
        body.put("msgExpireSec", msgExpireSec);
        body.put("maxConcurrentDispatch", maxConcurrentDispatch);
        body.put("allowSelfExecute", allowSelfExecute);
        body.put("reportEnable", reportEnable);
        body.put("reportTtlSec", reportTtlSec);
        body.put("reportHashPrefix", reportHashPrefix);
        body.put("reportMaxErrorLines", reportMaxErrorLines);
        body.put("securityEnable", securityEnable);
        body.put("securityReadOnlyPermissionCode", securityReadOnlyPermissionCode);
        body.put("securityContextTtlSec", securityContextTtlSec);
        body.put("loadedAt", loadedAt);
        return body;
    }
}
