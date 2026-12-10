package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 【P3-33】集群预热指令消息。
 *
 * <p>字段刻意全部用基本类型 / 包装类型，便于 Jackson 往返，也避免时间类型在不同 JDK 版本下的序列化差异。
 * {@code version} 用于字段演进：v1 是 P3-33 的原始报文（没有身份信息），v2 是 P3-35 新增
 * {@code triggerUserTenantId} 之后的报文。<b>v1/v2 都能被消费</b>，只是 v1 不注入受限安全上下文。</p>
 *
 * <p>报文里带 {@code senderInstanceId}，订阅端据此判断"是不是自己发的"，配合
 * {@code allowSelfExecute=false} 实现"只广播不本地执行"。</p>
 *
 * <p><b>兼容性约定</b>：v1 的 10 参构造器必须永远可用（存量报文与单测都依赖它），
 * 因此这里额外保留一个 10 参构造器，租户位默认 {@code null}。</p>
 *
 * @param version              消息版本（1=旧版无身份，2=带租户位）
 * @param cmdId                指令 ID（UUID，订阅端用它去重）
 * @param kbId                 目标知识库
 * @param triggerUserId        缓存 key 归属用户（0=系统身份）
 * @param topK                 召回条数（必须与真实请求一致才能命中）
 * @param windowDays           历史回看天数（null=默认）
 * @param submitTime           提交时间
 * @param expireAt             过期时间（毫秒时间戳，超过即丢弃）
 * @param traceId              链路追踪 ID
 * @param senderInstanceId     发送方实例 ID
 * @param triggerUserTenantId  【P3-35】触发者租户 ID（当前项目无租户模型，仅作前向兼容元数据）
 * @author 企业智能知识库项目组
 */
public record WarmupClusterCmd(int version,
                               String cmdId,
                               Long kbId,
                               Long triggerUserId,
                               int topK,
                               Integer windowDays,
                               long submitTime,
                               long expireAt,
                               String traceId,
                               String senderInstanceId,
                               Long triggerUserTenantId) {

    /** 旧版消息版本：P3-33 原始报文，没有身份信息。 */
    public static final int LEGACY_VERSION = 1;

    /** 当前消息版本：P3-35 起带租户位，可承载受限安全上下文。 */
    public static final int CURRENT_VERSION = 2;

    /**
     * v1 兼容构造器：租户位补 {@code null}（存量报文与单测走这里）。
     *
     * @param version          消息版本
     * @param cmdId            指令 ID
     * @param kbId             目标知识库
     * @param triggerUserId    触发者
     * @param topK             召回条数
     * @param windowDays       历史窗口
     * @param submitTime       提交时间
     * @param expireAt         过期时间
     * @param traceId          链路 ID
     * @param senderInstanceId 发送方实例
     */
    public WarmupClusterCmd(int version, String cmdId, Long kbId, Long triggerUserId, int topK,
                            Integer windowDays, long submitTime, long expireAt,
                            String traceId, String senderInstanceId) {
        this(version, cmdId, kbId, triggerUserId, topK, windowDays, submitTime, expireAt,
                traceId, senderInstanceId, null);
    }

    /**
     * 构造一条新指令（自动生成 cmdId / 时间戳），租户位为 {@code null}。
     *
     * @param kbId             知识库
     * @param triggerUserId    触发者
     * @param topK             召回条数
     * @param windowDays       历史窗口天数
     * @param expireSec        有效期（秒）
     * @param traceId          链路 ID（可为 null）
     * @param senderInstanceId 发送方实例 ID
     * @return 指令
     */
    public static WarmupClusterCmd of(Long kbId, Long triggerUserId, int topK, Integer windowDays,
                                      int expireSec, String traceId, String senderInstanceId) {
        return ofWithTenant(kbId, triggerUserId, topK, windowDays, expireSec, traceId,
                senderInstanceId, null);
    }

    /**
     * 【P3-35】构造一条带租户位的 v2 指令。
     *
     * @param kbId             知识库
     * @param triggerUserId    触发者
     * @param topK             召回条数
     * @param windowDays       历史窗口天数
     * @param expireSec        有效期（秒）
     * @param traceId          链路 ID（可为 null）
     * @param senderInstanceId 发送方实例 ID
     * @param tenantId         租户 ID（可为 null）
     * @return 指令
     */
    public static WarmupClusterCmd ofWithTenant(Long kbId, Long triggerUserId, int topK,
                                                Integer windowDays, int expireSec, String traceId,
                                                String senderInstanceId, Long tenantId) {
        long now = System.currentTimeMillis();
        long ttlMs = Math.max(1, expireSec) * 1_000L;
        return new WarmupClusterCmd(CURRENT_VERSION, UUID.randomUUID().toString(), kbId,
                triggerUserId == null ? 0L : triggerUserId, topK, windowDays, now, now + ttlMs,
                traceId, senderInstanceId, tenantId);
    }

    /**
     * 是否已过期。
     *
     * @param now 当前时间
     * @return true=过期
     */
    public boolean expired(long now) {
        return expireAt > 0L && now > expireAt;
    }

    /**
     * 版本是否受支持（v1 与 v2 都接受，升级期间新旧实例可共存）。
     *
     * @return true=支持
     */
    public boolean supported() {
        return version == LEGACY_VERSION || version == CURRENT_VERSION;
    }

    /**
     * 【P3-35】是否具备身份信息、可以注入受限安全上下文。
     *
     * @return true=v2 及以上
     */
    public boolean securityCapable() {
        return version >= CURRENT_VERSION;
    }

    /**
     * 【P3-35】是否携带真实触发者（0 视为系统身份，无法构建用户上下文）。
     *
     * @return true=有真实用户
     */
    public boolean hasTriggerUser() {
        return triggerUserId != null && triggerUserId > 0L;
    }

    /**
     * 单行摘要（日志用，不含敏感信息）。
     *
     * @return 摘要
     */
    public String summary() {
        return "cmdId=" + cmdId + ", version=" + version + ", kbId=" + kbId
                + ", triggerUserId=" + triggerUserId + ", tenantId=" + triggerUserTenantId
                + ", topK=" + topK + ", sender=" + senderInstanceId;
    }

    /**
     * 端点视图。
     *
     * @return 有序字段
     */
    public Map<String, Object> view() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("version", version);
        body.put("cmdId", cmdId);
        body.put("kbId", kbId);
        body.put("triggerUserId", triggerUserId);
        body.put("triggerUserTenantId", triggerUserTenantId);
        body.put("topK", topK);
        body.put("windowDays", windowDays);
        body.put("submitTime", submitTime);
        body.put("expireAt", expireAt);
        body.put("traceId", traceId);
        body.put("senderInstanceId", senderInstanceId);
        return body;
    }
}
